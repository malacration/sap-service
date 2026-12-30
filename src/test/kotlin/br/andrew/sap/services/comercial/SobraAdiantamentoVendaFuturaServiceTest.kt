package br.andrew.sap.services.comercial

import JournalEntry
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.documents.DownPaymentService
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
    private val contratos = mock<ContratoVendaFuturaService>()
    private val odbc = mock<OdbcClient>()
    private val apropriado = Document("C1", null, listOf(), "2").also { it.docEntry = 77; it.docNum = "77" }

    private fun service() = SobraAdiantamentoVendaFuturaService(
        adiantamentos, apropriacao, contratos, odbc, BigDecimal("1.00"))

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

    @Test
    fun `sem sobra apropria como antes, sem lancamento de ganho`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.00")))
        outrasEntregas()
        whenever(apropriacao.conciliar(any(), any(), any(), anyOrNull(), anyOrNull(), eq(true))).doReturn(apropriado)

        service().apropriar(entrega, vfet)

        verify(apropriacao).conciliar(eq(entrega), eq(vfet), any(), anyOrNull(), anyOrNull(), eq(true))
    }

    @Test
    fun `sobra de centavos permanece como credito sem ganho`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.07")))
        outrasEntregas()
        val sacado = argumentCaptor<List<DownPaymentsToDraw>>()
        whenever(apropriacao.conciliar(any(), any(), sacado.capture(), anyOrNull(), anyOrNull(), eq(true))).doReturn(apropriado)
        service().apropriar(entrega, vfet)
        assertEquals(0, BigDecimal("100.00").compareTo(sacado.firstValue.single().grossAmountToDraw))
    }

    @Test
    fun `apropriacao que parou sem conciliar e retomada mesmo sem adiantamento livre`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf())
        outrasEntregas()
        whenever(apropriacao.retomar(entrega, vfet)).doReturn(apropriado)
        assertEquals(apropriado, service().apropriar(entrega, vfet))
        verify(apropriacao, never()).conciliar(any(), any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `ganho estornado no SAP nao trava a nota`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/lancamento-ativo-por-memo.sql"))
        assertTrue(sql.contains("lancamento.\"StornoToTr\" IS NULL"))
        assertTrue(sql.contains("estorno.\"StornoToTr\" = lancamento.\"TransId\""))
        assertTrue(sql.contains("partida.\"BPLId\" = :filial"))
    }

    @Test
    fun `adiantamento que nao cobre a nota fica para a baixa com spread`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("99.95")))
        outrasEntregas()

        assertEquals(null, service().apropriar(entrega, vfet))
        verify(apropriacao, never()).conciliar(any(), any(), any(), anyOrNull(), anyOrNull(), eq(true))
    }

    @Test
    fun `ganho de sobra existente exige revisao manual`() {
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("100.07")))
        outrasEntregas()
        whenever(odbc.consultar(any(), eq(mapOf("referencia" to "9001", "codigo" to "AROU",
            "memo" to "Sobra adt NF 9001 Cont 658", "filial" to 2)), any())).doReturn(QueryResponse(rows = listOf(mapOf("TransId" to 901))))
        assertThrows<IllegalStateException> { service().apropriar(entrega, vfet) }

        // perna solta tambem quando o adiantamento nao cobre mais a nota (antes ficava em silencio)
        whenever(adiantamentos.adiantamentosAbertos(entrega)).doReturn(listOf(adt("99.95")))
        assertThrows<IllegalStateException> { service().apropriar(entrega, vfet) }
        verify(apropriacao, never()).conciliar(any(), any(), any(), anyOrNull(), anyOrNull(), eq(true))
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
        assertTrue(sql.contains("FROM ORIN devolucao"))
        assertTrue(sql.contains("linha.\"BaseEntry\" = entrega.\"DocEntry\""))
        assertTrue(!sql.contains("entrega.\"U_vf_estornada\""))
        assertTrue(sql.contains("apropriacao.\"U_TX_DocEntryRef\" = entrega.\"DocEntry\""))
        assertTrue(sql.contains("pedido.\"DocStatus\" = 'O'"))
        assertTrue(!sql.contains("/*"))
    }
}
