package br.andrew.sap.services.comercial

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.comercial.ReconciliationRow
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

/** Sobra de centavos do adiantamento depois da apropriacao (ClickUp 17tvzmuy3nx). */
class SobraAdiantamentoVendaFuturaServiceTest {

    private val adiantamentos = mock<DownPaymentService>()
    private val apropriacao = mock<ApropriacaoVendaFuturaService>()
    private val journals = mock<JournalEntriesService>()
    private val contratos = mock<ContratoVendaFuturaService>()
    private val odbc = mock<OdbcClient>()
    private val apropriado = Document("C1", null, listOf(), "2").also { it.docEntry = 77; it.docNum = "77" }

    private fun service(tolerancia: String = "0.10", contaGanho: String = "4.9.9.01") = SobraAdiantamentoVendaFuturaService(
        adiantamentos, apropriacao, journals, contratos, odbc,
        BigDecimal(tolerancia), BigDecimal("1.00"), "1.1.2.01", contaGanho)

    private val entrega = Invoice("C1", null, listOf(Product("PAC1", "1", "100.00").also {
        it.CostingCode = "A"; it.CostingCode2 = "B"
    }), "2").also {
        it.docEntry = 500; it.docNum = "9001"; it.U_venda_futura = 658; it.DocTotal = "100.00"
    }
    private val vfet = JournalEntry(listOf(), "Reclassificacao").also { it.JdtNum = 1 }

    private fun adt(total: String) = DownPayment("C1", null, listOf(), "2").also {
        it.docEntry = 10; it.docNum = "10"; it.DocTotal = total; it.apropriado = BigDecimal.ZERO
    }

    private fun outrasEntregas(vararg linhas: Map<String, Any?>) {
        whenever(odbc.consultar(any(), any(), any())).doReturn(QueryResponse(rows = linhas.toList()))
    }

    private fun salvaLancamento(): org.mockito.kotlin.KArgumentCaptor<JournalEntry> {
        val captor = argumentCaptor<JournalEntry>()
        whenever(journals.getAll(eq(JournalEntry::class.java), any())).doReturn(listOf())
        whenever(journals.save(captor.capture())).thenAnswer {
            val enviado = it.getArgument<JournalEntry>(0)
            val json = OData().mapper.writeValueAsString(enviado)
            val map = OData().mapper.readValue(json, LinkedHashMap::class.java) as LinkedHashMap<String, Any?>
            map["JdtNum"] = 900
            OData(linkedMapOf("value" to OData().mapper.writeValueAsString(map)))
        }
        return captor
    }

    @Test
    fun `sem sobra apropria como antes, sem lancamento de ganho`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.00")))
        outrasEntregas()
        whenever(apropriacao.conciliar(any(), any(), any(), any(), anyOrNull(), any())).doReturn(apropriado)

        service().apropriar(entrega, vfet)

        verify(apropriacao).conciliar(eq(entrega), eq(vfet), any(), any(), anyOrNull(), eq(listOf()))
        verify(journals, never()).save(any())
    }

    @Test
    fun `sobra dentro da tolerancia saca tudo e lanca o ganho no lado do debito`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.07")))
        outrasEntregas()
        whenever(apropriacao.apropriacoesAtivas(entrega)).doReturn(listOf())
        val lancamento = salvaLancamento()
        val sacado = argumentCaptor<List<DownPaymentsToDraw>>()
        val debitos = argumentCaptor<List<ReconciliationRow>>()
        whenever(apropriacao.conciliar(any(), any(), sacado.capture(), any(), anyOrNull(), debitos.capture())).doReturn(apropriado)

        service().apropriar(entrega, vfet)

        assertEquals(0, BigDecimal("100.07").compareTo(sacado.firstValue.single().grossAmountToDraw))
        val linhas = lancamento.firstValue.journalEntryLines
        val controle = linhas.single { it.AccountCode == "1.1.2.01" }
        val ganho = linhas.single { it.AccountCode == "4.9.9.01" }
        assertEquals(0.07, controle.debit)
        assertEquals("C1", controle.ShortName)
        assertEquals(0.07, ganho.Credit)
        assertEquals("9001", lancamento.firstValue.Reference)
        assertEquals("AROU", lancamento.firstValue.TransactionCode)
        assertEquals(1, debitos.firstValue.size)
        assertEquals(0.07, debitos.firstValue.single().reconcileAmount())
    }

    @Test
    fun `outra entrega aberta no contrato nao absorve a sobra`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.07")))
        outrasEntregas(mapOf("Tipo" to "PEDIDO", "DocEntry" to 3, "DocNum" to 3))
        val sacado = argumentCaptor<List<DownPaymentsToDraw>>()
        whenever(apropriacao.conciliar(any(), any(), sacado.capture(), any(), anyOrNull(), any())).doReturn(apropriado)

        service().apropriar(entrega, vfet)

        assertEquals(0, BigDecimal("100.00").compareTo(sacado.firstValue.single().grossAmountToDraw))
        verify(journals, never()).save(any())
    }

    @Test
    fun `sem conta de ganho ou com falha na consulta nao absorve`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.07")))
        val sacado = argumentCaptor<List<DownPaymentsToDraw>>()
        whenever(apropriacao.conciliar(any(), any(), sacado.capture(), any(), anyOrNull(), any())).doReturn(apropriado)

        service(contaGanho = "").apropriar(entrega, vfet)
        whenever(odbc.consultar(any(), any(), any())).thenThrow(RuntimeException("odbc fora"))
        service().apropriar(entrega, vfet)

        sacado.allValues.forEach { assertEquals(0, BigDecimal("100.00").compareTo(it.single().grossAmountToDraw)) }
        verify(journals, never()).save(any())
    }

    @Test
    fun `adiantamento que nao cobre a nota fica para a baixa com spread`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("99.95")))
        outrasEntregas()

        assertEquals(null, service().apropriar(entrega, vfet))
        verify(apropriacao, never()).conciliar(any(), any(), any(), any(), anyOrNull(), any())
    }

    @Test
    fun `entrega ja apropriada nao gera lancamento de ganho solto`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.07")))
        outrasEntregas()
        whenever(apropriacao.apropriacoesAtivas(entrega)).doReturn(listOf(ApropriacaoAtiva("1", "1", BigDecimal("100"))))

        assertThrows<EntregaJaApropriadaException> { service().apropriar(entrega, vfet) }
        verify(journals, never()).save(any())
    }

    @Test
    fun `retentativa reaproveita o lancamento de ganho da tentativa anterior`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.07")))
        outrasEntregas()
        whenever(apropriacao.apropriacoesAtivas(entrega)).doReturn(listOf())
        val anterior = JournalEntry(listOf(
            JournalEntryLines("1.1.2.01", 0.07, 0.0, 2).also { it.ShortName = "C1"; it.Line_ID = 0 },
            JournalEntryLines("4.9.9.01", 0.0, 0.07, 2).also { it.Line_ID = 1 },
        ), "Sobra adt NF 9001 Cont 658").also { it.JdtNum = 901 }
        whenever(journals.getAll(eq(JournalEntry::class.java), any())).doReturn(listOf(anterior))
        whenever(apropriacao.conciliar(any(), any(), any(), any(), anyOrNull(), any())).doReturn(apropriado)

        service().apropriar(entrega, vfet)

        verify(journals, never()).save(any())
    }

    @Test
    fun `tolerancia acima do spread maximo e recusada na subida`() {
        assertThrows<IllegalArgumentException> { service(tolerancia = "1.50") }
    }

    @Test
    fun `lista sobra de centavos so quando nenhuma entrega pode usar o saldo`() {
        val contrato = Contrato(1, "C1", mutableListOf<Item>(), 1, "Cliente", 2)
        whenever(contratos.getById("658")).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(adiantamentos.adiantamentosAbertos("C1", 658)).doReturn(listOf(adt("100.00").also { it.apropriado = BigDecimal("99.96") }))
        outrasEntregas()

        val sobras = service().listarSobras(658)
        assertEquals(1, sobras.size)
        assertEquals(0, BigDecimal("0.04").compareTo(sobras.single().Sobra))

        outrasEntregas(mapOf("Tipo" to "NF", "DocEntry" to 3, "DocNum" to 3))
        assertTrue(service().listarSobras(658).isEmpty())
    }

    @Test
    fun `saldo grande nao e sobra de centavos`() {
        val contrato = Contrato(1, "C1", mutableListOf<Item>(), 1, "Cliente", 2)
        whenever(contratos.getById("658")).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(adiantamentos.adiantamentosAbertos("C1", 658)).doReturn(listOf(adt("500.00")))
        outrasEntregas()

        assertTrue(service().listarSobras(658).isEmpty())
    }

    @Test
    fun `consulta de outras entregas cobre nota sem apropriacao e pedido aberto`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/venda-futura-outras-entregas-abertas.sql"))
        assertTrue(sql.contains("entrega.\"DocEntry\" <> :nota"))
        assertTrue(sql.contains("apropriacao.\"U_TX_DocEntryRef\" = entrega.\"DocEntry\""))
        assertTrue(sql.contains("pedido.\"DocStatus\" = 'O'"))
        assertTrue(!sql.contains("/*"))
    }
}
