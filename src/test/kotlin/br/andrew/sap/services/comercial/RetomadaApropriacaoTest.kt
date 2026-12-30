package br.andrew.sap.services.comercial

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.PartidaRedutora
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.web.client.ResourceAccessException
import java.math.BigDecimal

/**
 * Apropriacao e conciliacao sao dois passos no SAP. O SAP aqui e uma redutora em memoria: cada gravacao aceita muda
 * as partidas que a consulta devolve, para provar que parar em qualquer ponto e repetir termina com um documento so.
 */
class RetomadaApropriacaoTest {
    private val conta = "1.1.2.01"
    private val invoices = mock<InvoiceService>()
    private val journals = mock<JournalEntriesService>()
    private val recons = mock<InternalReconciliationsService>()
    private val batch = mock<BatchService>()
    private val odbc = mock<OdbcClient>()
    private val adiantamentos = mock<DownPaymentService>()

    private val nota = Invoice("C1", null, listOf(Product("PAC1", "1", "100.00").also { it.CostingCode = "A"; it.CostingCode2 = "B" }), "2").also {
        it.docEntry = 500; it.docNum = "9001"; it.U_venda_futura = 658; it.DocTotal = "100.00"
    }
    private val vfet = JournalEntry(listOf(JournalEntryLines(conta, 100.0, 0.0, 2)), memo(nota)).also {
        it.JdtNum = 1; it.TransactionCode = "VFET"; it.Reference = "9001"
    }
    private fun memo(n: Invoice) = br.andrew.sap.schedules.futura.memoReclassificacaoEntrega(n)

    private val partidas = mutableListOf(partida("VFET", 1, debito = "100.00"))
    private var apropriacoes = 0
    private var ajustes = 0
    private var conciliacoes = 0
    /** Falha a lancar na proxima conciliacao; [gravaAntes] = o SAP gravou e a resposta se perdeu. */
    private var falhaConciliacao: Exception? = null
    private var gravaAntes = false
    /** O SAP recusa o lote que troca o codigo de um lancamento de mes bloqueado. */
    private var mesBloqueado = false

    private fun partida(origem: String, transId: Int, debito: String = "0", credito: String = "0") =
        PartidaRedutora(origem, transId, 0, "C1", BigDecimal(debito), BigDecimal(credito))
    private fun odata(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(v)))
    private fun saque(valor: String) = DownPaymentsToDraw().also { it.docEntry = 10; it.grossAmountToDraw = BigDecimal(valor) }

    private fun gravarApropriacao(i: Invoice) {
        apropriacoes++
        partidas += partida("APROPRIACAO", 77, credito = i.downPaymentsToDraw!!.sumOf { it.grossAmountToDraw!! }.toPlainString())
    }

    init {
        whenever(invoices.save(any())).doAnswer { gravarApropriacao(it.getArgument(0)); odata(nota) }
        whenever(invoices.getById(any<String>())).doAnswer { odata(Invoice("C1", null, listOf(), "2").also { d -> d.docEntry = 77; d.docNum = "77" }) }
        whenever(invoices.getById(500)).doAnswer { odata(nota) }
        whenever(invoices.cancel(any())).doAnswer { partidas.removeIf { p -> p.origem == "APROPRIACAO" }; apropriacoes--; null }
        whenever(journals.getAll(eq(JournalEntry::class.java), any())).doAnswer { listOf(vfet) }
        whenever(batch.run(any<BatchList>())).doAnswer { chamada ->
            val lote = chamada.getArgument<BatchList>(0).toList()
            if (lote.any { it.service === recons }) {
                val falha = falhaConciliacao
                val troca = lote.any { it.payload is br.andrew.sap.model.transaction.UpdateTransactionCode }
                if (mesBloqueado && troca) throw BatchRecusadoException("-4013 Posting period locked")
                if (falha == null || gravaAntes) { conciliacoes++; partidas.clear(); if (troca) vfet.TransactionCode = "VFEC" }
                falhaConciliacao = null
                if (falha != null) throw falha
            } else lote.forEach {
                when (val doc = it.payload) {
                    is Invoice -> gravarApropriacao(doc)
                    is JournalEntry -> { ajustes++; partidas += partida("SPREAD", 88, credito = doc.journalEntryLines.sumOf { l -> l.Credit }.toString()) }
                }
            }
            listOf<br.andrew.sap.services.batch.BatchResponse>()
        }
        whenever(odbc.consultar(any(), any(), any())).doAnswer { c ->
            val p = c.getArgument<Map<String, Any?>>(1)
            QueryResponse(rows = when (p.keys) {
                setOf("lancamentos") -> if (mesBloqueado) listOf(mapOf("TransId" to 1)) else listOf()
                emptySet<String>() -> if (mesBloqueado && conciliacoes > 0) listOf(mapOf("TransId" to 1, "Codigo" to "VFEC", "Aberta" to "N")) else listOf()
                setOf("nota") -> if (c.getArgument<Int>(2) == 1) listOf(mapOf("Devolvido" to "0"))
                    else List(apropriacoes) { mapOf("DocEntry" to 77, "DocNum" to 77, "Apropriado" to "100") }
                setOf("nota", "vfet", "conta") -> partidas.map { mapOf("Origem" to it.origem, "TransId" to it.transId, "Linha" to it.linha,
                    "ShortName" to it.shortName, "Debito" to it.debito.toPlainString(), "Credito" to it.credito.toPlainString()) }
                else -> listOf(mapOf("TransId" to 88))
            })
        }
    }

    private val service = ApropriacaoVendaFuturaService(invoices, journals, recons, batch, odbc, "FIN1", 10, 9, conta)
    private val devolucao = mock<ApropriacaoDevolucaoService> { on { partidasRedutora(500, 1) }.doAnswer { partidas.toList() } }
    private val baixa = BaixaSpreadVendaFuturaService(invoices, journals, adiantamentos, service, odbc, devolucao, mock(),
        TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true), conta, "4.9.9.01", BigDecimal("1.00"))

    private fun livre(valor: String) = whenever(adiantamentos.adiantamentosAbertos(any<Invoice>())).doAnswer {
        if (apropriacoes > 0) listOf() else listOf(DownPayment("C1", null, listOf(), "2").also { it.docEntry = 10; it.docNum = "10"; it.DocTotal = valor })
    }

    @Test
    fun `contrato a espera de decisao recusa a baixa com spread sem gravar`() {
        livre("99.95")
        val contratos = mutableListOf<Int>()
        assertThrows<SituacaoRecusadaException> {
            baixa.baixarComSpread(500, BigDecimal("0.05"), "ana") { contratos += it; throw SituacaoRecusadaException("aguardando decisão") }
        }
        assertEquals(listOf(nota.U_venda_futura), contratos)
        assertEquals(listOf(0, 0), listOf(apropriacoes, conciliacoes))
    }

    @Test
    fun `resposta perdida na conciliacao nao cancela a apropriacao e a proxima chamada so concilia`() {
        falhaConciliacao = ResourceAccessException("timeout")
        assertThrows<ResourceAccessException> { service.conciliar(nota, vfet, listOf(saque("100.00"))) }
        verify(invoices, never()).cancel(any())

        assertEquals(77, service.conciliar(nota, vfet, listOf(saque("100.00"))).docEntry)
        assertEquals(listOf(1, 1), listOf(apropriacoes, conciliacoes))
    }

    @Test
    fun `recusa da conciliacao cancela a apropriacao`() {
        falhaConciliacao = BatchRecusadoException("recusado")
        assertThrows<Exception> { service.conciliar(nota, vfet, listOf(saque("100.00"))) }
        verify(invoices).cancel("77")
        assertEquals(0, apropriacoes)
    }

    @Test
    fun `apropriacao que nao fecharia com a redutora nao e gravada`() {
        partidas += partida("SPREAD", 70, credito = "0.05")
        assertThrows<IllegalStateException> { service.conciliar(nota, vfet, listOf(saque("100.00"))) }
        assertEquals(0, apropriacoes)
    }

    @Test
    fun `baixa com spread grava perda e apropriacao juntas`() {
        livre("99.95")
        val r = baixa.baixarComSpread(500, BigDecimal("0.05"), "ana")
        assertEquals(listOf(1, 1, 1), listOf(ajustes, apropriacoes, conciliacoes))
        assertEquals(88, r.JdtNumAjuste)
        assertEquals(0, BigDecimal("0.05").compareTo(r.Diferenca))
        verify(invoices, never()).save(anyOrNull())
    }

    @Test
    fun `baixa que parou antes de conciliar termina na repeticao sem lancar de novo`() {
        livre("99.95")
        falhaConciliacao = ResourceAccessException("timeout")
        assertThrows<ResourceAccessException> { baixa.baixarComSpread(500, BigDecimal("0.05"), "ana") }
        val r = baixa.baixarComSpread(500, BigDecimal("0.05"), "bia")
        assertEquals(listOf(1, 1, 1), listOf(ajustes, apropriacoes, conciliacoes))
        assertEquals(0, BigDecimal("0.05").compareTo(r.Diferenca))
    }

    @Test
    fun `recusa da conciliacao da baixa mantem ajuste e apropriacao para a repeticao`() {
        livre("99.95")
        falhaConciliacao = BatchRecusadoException("recusado")
        val erro = assertThrows<IllegalStateException> { baixa.baixarComSpread(500, BigDecimal("0.05"), "ana") }
        assertTrue(erro.message!!.contains("Repita a baixa"))
        verify(invoices, never()).cancel(any())
        baixa.baixarComSpread(500, BigDecimal("0.05"), "ana")
        assertEquals(listOf(1, 1, 1), listOf(ajustes, apropriacoes, conciliacoes))
    }

    @Test
    fun `ajuste antigo solto e reaproveitado so com o mesmo valor`() {
        livre("99.95")
        partidas += partida("SPREAD", 70, credito = "0.05")
        assertEquals(70, baixa.baixarComSpread(500, BigDecimal("0.05"), "ana").JdtNumAjuste)
        assertEquals(listOf(0, 1, 1), listOf(ajustes, apropriacoes, conciliacoes))
    }

    @Test
    fun `ajuste solto de outro valor para sem gravar`() {
        livre("99.95")
        partidas += partida("SPREAD", 70, credito = "0.03")
        assertTrue(assertThrows<Exception> { baixa.baixarComSpread(500, BigDecimal("0.05"), "ana") }.message!!.contains("70"))
        assertEquals(listOf(0, 0, 0), listOf(ajustes, apropriacoes, conciliacoes))
    }

    @Test
    fun `VFET de mes bloqueado concilia sem trocar o codigo e nao e apropriado de novo`() {
        mesBloqueado = true
        assertEquals(77, service.conciliar(nota, vfet, listOf(saque("100.00"))).docEntry)
        assertEquals("VFET", vfet.TransactionCode)
        repeat(2) { assertThrows<EntregaJaApropriadaException> { service.conciliar(nota, vfet, listOf(saque("100.00"))) } }
        verify(invoices, never()).cancel(any())
        assertEquals(listOf(1, 1), listOf(apropriacoes, conciliacoes))
    }

    @Test
    fun `entrega apropriada de mes bloqueado sai da lista de baixa e recusa a baixa`() {
        mesBloqueado = true
        livre("99.95")
        whenever(invoices.getAll(eq(Invoice::class.java), any())).doAnswer { listOf(nota) }
        assertEquals(1, baixa.listarPendentes(658).size)
        baixa.baixarComSpread(500, BigDecimal("0.05"), "ana")
        assertEquals("VFET", vfet.TransactionCode)
        assertEquals(0, baixa.listarPendentes(658).size)
        assertTrue(assertThrows<Exception> { baixa.baixarComSpread(500, BigDecimal("0.05"), "ana") }.message!!.contains("já está conciliada"))
        assertEquals(listOf(1, 1, 1), listOf(ajustes, apropriacoes, conciliacoes))
    }
}
