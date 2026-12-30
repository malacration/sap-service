package br.andrew.sap.services.comercial.devolucao.v2

import JournalEntry
import br.andrew.sap.model.sap.comercial.InternalReconciliations
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.ApropriacaoVendaFuturaService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal

/**
 * Passo k da devolucao com os valores do spike em HMG (contrato 627, NF 75656 de R$ 1.250, devolucao
 * 3177 de R$ 375, adiantamento 13933): reapropria 875 sacando primeiro o adiantamento da apropriacao
 * cancelada, depois concilia VFET x (VFDV + apropriacao nova) e marca VFEC.
 */
class ApropriacaoDevolucaoServiceTest {

    private val odbc = mock<OdbcClient>()
    private val adiantamentos = mock<DownPaymentService>()
    private val apropriacao = mock<ApropriacaoVendaFuturaService>()
    private val batch = mock<BatchService>()
    private val invoices = mock<InvoiceService>()
    private val recons = mock<InternalReconciliationsService>()
    private val journals = mock<JournalEntriesService>()
    private val service = ApropriacaoDevolucaoService(odbc, adiantamentos, apropriacao, batch, invoices, recons, journals, "2.1.2.001.00004", "4.1.1.001.00001")

    private val nota = Invoice("C1", null, listOf(Product("PAC0000099", "10", "155.28").also { it.CostingCode = "CC1"; it.CostingCode2 = "CC2" }), "11").also {
        it.docEntry = 273730; it.docNum = "75656"; it.U_venda_futura = 627; it.DocTotal = "1250.0"
    }
    private var codigo = "VFET"
    private val lotes = mutableListOf<BatchList>()

    private fun plano(vararg extra: Map<String, Any?>) = QueryResponse(rows = listOf(
        mapOf("Origem" to "DEVOLUCAO", "DocEntry" to 326673, "DocNum" to "3177", "Valor" to 375.0, "Texto" to "op-1"),
        mapOf("Origem" to "PERIODO", "Data" to "2026-12-18", "Texto" to "N"),
    ) + extra)

    private fun partida(origem: String, transId: Int, linha: Int, debito: String, credito: String, op: String? = null, doc: Int? = null) =
        mapOf("Origem" to origem, "TransId" to transId, "Linha" to linha, "ShortName" to "C1", "Debito" to debito, "Credito" to credito,
            "Operacao" to op, "Documento" to doc)

    private var bloqueado = false

    private fun cenario(planos: List<QueryResponse>, partidas: List<QueryResponse>) {
        whenever(odbc.consultar(argThat { contains("IN (:lancamentos)") }, any(), any()))
            .thenAnswer { QueryResponse(rows = if (bloqueado) listOf(mapOf("TransId" to 1533472)) else listOf()) }
        whenever(odbc.consultar(argThat { contains("'APROPRIACAO' AS \"Origem\"") }, any(), any()))
            .doReturn(planos.first(), *planos.drop(1).toTypedArray())
        whenever(odbc.consultar(argThat { contains("FROM lancamento x") }, any(), any()))
            .doReturn(partidas.first(), *partidas.drop(1).toTypedArray())
        whenever(batch.run(any<BatchList>())).thenAnswer { lotes += it.getArgument<BatchList>(0); listOf<Any>() }
        whenever(apropriacao.montarApropriacao(any(), anyOrNull(), any(), anyOrNull(), anyOrNull()))
            .thenAnswer { Invoice("C1", null, listOf(), "11").also { inv -> inv.U_operacao_portal = it.getArgument(4) } }
    }

    private fun adiantamento(docEntry: Int, total: String, apropriado: String) = DownPayment("C1", null, listOf(), "11").also {
        it.docEntry = docEntry; it.DocTotal = total; it.apropriado = BigDecimal(apropriado)
    }

    private fun fechar() = service.fecharRedutora(nota, 1533472, "op-1", listOf(13933), "3177", { codigo }, { })

    @Test
    fun `parcial reapropria o saldo e depois concilia e marca VFEC`() {
        val abertas = QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"), partida("VFDV", 1537811, 0, "0", "375")))
        val depois = QueryResponse(rows = abertas.rows + partida("APROPRIACAO", 1537812, 0, "0", "875", "op-1", 275220))
        val novaApropriacao = mapOf("Origem" to "APROPRIACAO", "DocEntry" to 275220, "DocNum" to "75835", "TransId" to 1537812,
            "Valor" to -875.0, "Texto" to "op-1")
        cenario(listOf(plano(), plano(novaApropriacao)), listOf(abertas, depois))
        // outro adiantamento antes na lista: o da apropriacao cancelada (13933) tem de vir primeiro
        whenever(adiantamentos.adiantamentosAbertos(nota)).doReturn(listOf(adiantamento(9999, "5000", "0"), adiantamento(13933, "1250", "375")))

        val r = fechar()

        assertEquals(2, lotes.size)
        val draws = argumentCaptor<List<br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw>>()
        verify(apropriacao).montarApropriacao(eq(nota), eq(1533472), draws.capture(), anyOrNull(), eq("op-1"))
        assertEquals(listOf(13933), draws.firstValue.map { it.docEntry })
        assertEquals(BigDecimal("875"), draws.firstValue.single().grossAmountToDraw!!.stripTrailingZeros().let { BigDecimal(it.toPlainString()) })
        val segundo = lotes[1].toList()
        assertTrue(segundo[0].payload is InternalReconciliations)
        val recon = segundo[0].payload as InternalReconciliations
        assertEquals(setOf(1533472, 1537811, 1537812), recon.internalReconciliationOpenTransRows!!.map { it.transId }.toSet())
        assertTrue(segundo[1].payload is UpdateTransactionCode)
        assertEquals("APROPRIACAO", r.apropriacao!!.tipo)
        assertEquals(275220, r.apropriacao!!.docEntry)
        assertEquals(BigDecimal("875"), r.valorReapropriado.stripTrailingZeros().let { BigDecimal(it.toPlainString()) })
        assertTrue(r.avisos.isEmpty())
    }

    @Test
    fun `adiantamento que nao cobre o saldo termina com aviso e nada gravado`() {
        cenario(listOf(plano()), listOf(QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"), partida("VFDV", 1537811, 0, "0", "375")))))
        whenever(adiantamentos.adiantamentosAbertos(nota)).doReturn(listOf(adiantamento(13933, "1250", "1000")))

        val r = fechar()

        verify(batch, never()).run(any<BatchList>())
        assertNull(r.apropriacao)
        assertTrue(r.avisos.single().contains("R$ 875,00"), r.avisos.toString())
    }

    @Test
    fun `sobra na reapropriacao permanece no adiantamento`() {
        val abertas = QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"), partida("VFDV", 1537811, 0, "0", "375")))
        val depois = QueryResponse(rows = abertas.rows + partida("APROPRIACAO", 1537812, 0, "0", "875", "op-1", 275220))
        cenario(listOf(plano(), plano()), listOf(abertas, depois))
        whenever(adiantamentos.adiantamentosAbertos(nota)).doReturn(listOf(adiantamento(13933, "875.05", "0")))
        fechar()
        val draws = argumentCaptor<List<br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw>>()
        verify(apropriacao).montarApropriacao(eq(nota), eq(1533472), draws.capture(), anyOrNull(), eq("op-1"))
        assertEquals(0, BigDecimal("875.00").compareTo(draws.firstValue.single().grossAmountToDraw))
        assertEquals(1, lotes[0].size)
    }

    @Test
    fun `devolucao total so concilia VFET com os VFDV sem VFEC`() {
        val total = QueryResponse(rows = listOf(
            mapOf("Origem" to "DEVOLUCAO", "DocEntry" to 326673, "DocNum" to "3177", "Valor" to 1250.0),
            mapOf("Origem" to "PERIODO", "Data" to "2026-12-18", "Texto" to "N")))
        cenario(listOf(total), listOf(QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"), partida("VFDV", 1537811, 0, "0", "1250")))))

        val r = fechar()

        assertEquals(1, lotes.size)
        assertEquals(1, lotes[0].size)
        verify(adiantamentos, never()).adiantamentosAbertos(any<Invoice>())
        assertNull(r.apropriacao)
    }

    @Test
    fun `nova tentativa com a apropriacao gravada so concilia`() {
        val novaApropriacao = mapOf("Origem" to "APROPRIACAO", "DocEntry" to 275220, "DocNum" to "75835", "TransId" to 1537812,
            "Valor" to -875.0, "Texto" to "op-1")
        cenario(listOf(plano(novaApropriacao)), listOf(QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"),
            partida("VFDV", 1537811, 0, "0", "375"), partida("APROPRIACAO", 1537812, 0, "0", "875", "op-1", 275220)))))

        val r = fechar()

        verify(apropriacao, never()).montarApropriacao(any(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        assertEquals(1, lotes.size)
        assertEquals(2, lotes[0].size)
        assertEquals(275220, r.apropriacao!!.docEntry)
    }

    @Test
    fun `ja fechado nao grava nada`() {
        cenario(listOf(plano()), listOf(QueryResponse(rows = listOf())))
        fechar()
        verify(batch, times(0)).run(any<BatchList>())
    }

    @Test
    fun `VFEC ja marcado nao e marcado de novo`() {
        codigo = "VFEC"
        val novaApropriacao = mapOf("Origem" to "APROPRIACAO", "DocEntry" to 275220, "DocNum" to "75835", "TransId" to 1537812,
            "Valor" to -875.0, "Texto" to "op-1")
        cenario(listOf(plano(novaApropriacao)), listOf(QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"),
            partida("VFDV", 1537811, 0, "0", "375"), partida("APROPRIACAO", 1537812, 0, "0", "875", "op-1", 275220)))))
        fechar()
        assertEquals(1, lotes[0].size)
    }

    @Test
    fun `consulta que falha para a operacao`() {
        whenever(odbc.consultar(any(), any(), any())).thenThrow(RuntimeException("odbc fora"))
        assertThrows<IllegalStateException> { fechar() }
        assertTrue(service.planejar(273730, 1533472, "VFET").bloqueios.any { it.codigo == "CONSULTA_APROPRIACAO" })
    }

    private fun devolvido(total: String) = QueryResponse(rows = listOf(
        mapOf("Origem" to "DEVOLUCAO", "DocEntry" to 326673, "DocNum" to "3177", "Valor" to total),
        mapOf("Origem" to "PERIODO", "Data" to "2026-12-18", "Texto" to "N")))

    @Test
    fun `devolvido um centavo a mais fecha sem ganho e avisa que o credito e do cliente`() {
        // o VFDV ja veio limitado ao que restava da reclassificacao
        cenario(listOf(devolvido("1250.01")), listOf(QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"),
            partida("VFDV", 1537811, 0, "0", "375"), partida("VFDV", 1537812, 0, "0", "875")))))
        val r = fechar()
        assertTrue(lotes.single().toList().single().payload is InternalReconciliations)
        assertTrue(r.avisos.single().contains("crédito do cliente"), r.avisos.toString())
        verify(adiantamentos, never()).adiantamentosAbertos(any<Invoice>())
    }

    @Test
    fun `devolvido acima da tolerancia para`() {
        cenario(listOf(devolvido("1250.11")), listOf(QueryResponse(rows = listOf())))
        assertThrows<IllegalStateException> { fechar() }
    }

    @Test
    fun `devolvido um centavo a menos vira perda, nunca adiantamento, e concilia em seguida`() {
        val abertas = listOf(partida("VFET", 1533472, 1, "1250", "0"), partida("VFDV", 1537811, 0, "0", "1249.99"))
        cenario(listOf(devolvido("1249.99")), listOf(QueryResponse(rows = abertas),
            QueryResponse(rows = abertas + partida("SPREAD", 1537900, 1, "0", "0.01"))))
        val r = fechar()
        assertEquals(2, lotes.size)
        val perda = lotes[0].toList().single().payload as JournalEntry
        assertEquals(listOf("4.1.1.001.00001" to 0.01, "2.1.2.001.00004" to 0.0), perda.journalEntryLines.map { it.AccountCode to it.debit })
        assertEquals(listOf(0.0, 0.01), perda.journalEntryLines.map { it.Credit })
        assertEquals("75656", perda.Reference)
        assertTrue(perda.memo.startsWith("Ajuste de spread na baixa manual"), "chave das consultas da redutora")
        assertEquals(1, lotes[1].size)
        assertTrue(r.avisos.single().contains("conta de perda"))
        verify(adiantamentos, never()).adiantamentosAbertos(any<Invoice>())
    }

    @Test
    fun `sem conta de perda a operacao termina com aviso`() {
        val semConta = ApropriacaoDevolucaoService(odbc, adiantamentos, apropriacao, batch, invoices, recons, journals, "2.1.2.001.00004", "")
        cenario(listOf(devolvido("1249.99")), listOf(QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"),
            partida("VFDV", 1537811, 0, "0", "1249.99")))))
        val r = semConta.fecharRedutora(nota, 1533472, "op-1", listOf(), "3177", { codigo }, { })
        assertTrue(r.avisos.single().contains("baixa manual"))
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `mes bloqueado concilia o saldo reapropriado sem o VFEC`() {
        bloqueado = true
        val nova = mapOf("Origem" to "APROPRIACAO", "DocEntry" to 275220, "DocNum" to "75835", "TransId" to 1537812, "Valor" to -875.0, "Texto" to "op-1")
        cenario(listOf(plano(nova)), listOf(QueryResponse(rows = listOf(partida("VFET", 1533472, 1, "1250", "0"),
            partida("VFDV", 1537811, 0, "0", "375"), partida("APROPRIACAO", 1537812, 0, "0", "875", "op-1", 275220)))))
        assertEquals(275220, fechar().apropriacao!!.docEntry)
        assertTrue(lotes.single().single().payload is InternalReconciliations)
    }
}
