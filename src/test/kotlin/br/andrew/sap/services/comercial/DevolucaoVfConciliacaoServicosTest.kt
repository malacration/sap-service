package br.andrew.sap.services.comercial

import JournalEntry
import JournalEntryLines
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.schedules.futura.LancamentoAbertoVf
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.CreditNotesService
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
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.math.BigDecimal

class DevolucaoVfConciliacaoServicosTest {
    private val invoiceService = mock<InvoiceService>()
    private val reconService = mock<InternalReconciliationsService>()
    private val journal = mock<JournalEntriesService>()
    private val creditNotes = mock<CreditNotesService>()
    private val ctrl = "2.1.2.001.00004"

    private val aberto = { origem: String, trans: Int, line: Int, conta: String, deb: String, cred: String ->
        mapOf("Origem" to origem, "TransId" to trans, "LineId" to line, "ShortName" to "CLI", "Account" to conta,
            "BalDueDeb" to BigDecimal(deb), "BalDueCred" to BigDecimal(cred))
    }

    private fun apropriacao(rows: List<Map<String, Any?>> = listOf()) = ApropriacaoVendaFuturaService(
        invoiceService, mock<JournalEntriesService>(), reconService, mock<BatchService>(),
        mock<OdbcClient> { on { consultar(any(), any(), any()) } doReturn QueryResponse(rows = rows) },
        "FIN0000002", 10, 9, ctrl,
    )

    private val devolucao = Invoice("CLI", null, listOf(Product("X", "1", "1")), "2").also {
        it.docEntry = 351225; it.docNum = "3209"; it.U_venda_futura = 658
    }

    private fun estorno(rows: List<Map<String, Any?>> = listOf()) = EstornoReclassificacaoVendaFuturaService(
        journal, reconService, invoiceService, creditNotes, mock<DownPaymentService>(),
        apropriacao(rows), 10, "adt", "item", ctrl,
    )

    private fun vfdv(memo: String, bpl: Int) =
        JournalEntry(listOf(JournalEntryLines(ctrl, 0.0, 10.0, bpl)), memo).also { it.JdtNum = 1549985 }

    @Test
    fun `conciliar nao grava apropriacao se a linha do VFET nao tem saldo aberto`() {
        val vfet = JournalEntry(listOf(JournalEntryLines(ctrl, 100.0, 0.0, 2).also { it.Line_ID = 1 }), "m").also { it.JdtNum = 5 }
        val entrega = Invoice("CLI", null, listOf(Product("X", "1", "1")), "2").also { it.docEntry = 1; it.docNum = "1" }
        assertThrows<Exception> {
            apropriacao().conciliar(entrega, vfet, listOf(), saldoPorLinha = mapOf(0 to BigDecimal("10.00")))
        }
        verify(invoiceService, never()).save(anyOrNull())
    }

    @Test
    fun `devolucao copiada de mais de uma nota nao concilia`() {
        assertThrows<Exception> {
            estorno().conciliarDevolucao(devolucao, vfdv(estorno().memoVfdv(devolucao), 2), listOf(1, 2))
        }
        verify(reconService, never()).save(anyOrNull())
    }

    @Test
    fun `VFDV recuperado de outra filial ou contrato nao concilia`() {
        val s = estorno()
        assertThrows<Exception> { s.conciliarDevolucao(devolucao, vfdv(s.memoVfdv(devolucao), 5), listOf(1)) }
        assertThrows<Exception> { s.conciliarDevolucao(devolucao, vfdv("Reclassificação Devolução venda futura [999]. NF Num 3209", 2), listOf(1)) }
        verify(reconService, never()).save(anyOrNull())
    }

    private val linhasOk = listOf(
        aberto("NF", 10, 0, "1.1.2", "9617.60", "0"), aberto("VFET", 11, 0, "1.1.2", "0", "22240.70"),
        aberto("VFET", 11, 1, ctrl, "22240.70", "0"), aberto("VFDV", 1549985, 0, "1.1.2", "12623.10", "0"),
        aberto("VFDV", 1549985, 1, ctrl, "0", "12623.10"),
        // VFDV de outra devolucao da mesma nota: nao entra
        aberto("VFDV", 999, 0, "1.1.2", "50.00", "0"), aberto("VFDV", 999, 1, ctrl, "0", "50.00"),
    )

    @Test
    fun `VFDV correto concilia so o proprio VFDV e base repetida conta uma vez`() {
        val s = estorno(linhasOk)
        assertEquals(2, s.conciliarDevolucao(devolucao, vfdv(s.memoVfdv(devolucao), 2), listOf(1, 1)))
        val cap = argumentCaptor<br.andrew.sap.model.sap.comercial.InternalReconciliations>()
        verify(reconService, times(2)).save(cap.capture())
        val linhas = cap.allValues.map { r ->
            r.internalReconciliationOpenTransRows!!.map { Triple(it.creditOrDebit, it.transId to it.transRowId, it.reconcileAmount) }.toSet()
        }
        assertEquals(setOf(
            Triple("codDebit", 1549985 to 0, 12623.10), Triple("codDebit", 10 to 0, 9617.60), Triple("codCredit", 11 to 0, 22240.70)),
            linhas[0])
        assertEquals(setOf(Triple("codDebit", 11 to 1, 12623.10), Triple("codCredit", 1549985 to 1, 12623.10)), linhas[1])
    }

    @Test
    fun `mais de um VFET aberto nao concilia`() {
        val s = estorno(linhasOk + aberto("VFET", 77, 1, ctrl, "5.00", "0"))
        assertThrows<Exception> { s.conciliarDevolucao(devolucao, vfdv(s.memoVfdv(devolucao), 2), listOf(1)) }
        verify(reconService, never()).save(anyOrNull())
    }

    @Test
    fun `mais de uma nota base falha antes de lancar o VFDV`() {
        assertThrows<Exception> { estorno().validarAntesDeEstornar(devolucao, listOf(1, 2)) }
        verify(journal, never()).saveOrRecouverReference(anyOrNull())
    }

    private fun odata(n: Int) =
        OData(kotlin.collections.LinkedHashMap<String, Any?>().apply { put("value", List(n) { mapOf("DocEntry" to it) }) })

    @Test
    fun `mesmo DocNum, contrato e filial em duas devolucoes nao lanca VFDV nem concilia`() {
        org.mockito.kotlin.whenever(creditNotes.get(any<Filter>())).thenReturn(odata(2))
        assertThrows<Exception> { estorno(linhasOk).validarAntesDeEstornar(devolucao, listOf(1)) }
        verify(journal, never()).saveOrRecouverReference(anyOrNull())
        verify(reconService, never()).save(anyOrNull())
    }

    @Test
    fun `guarda filtra por contrato e filial e DocNum repetido em outro lugar segue`() {
        // o servidor ja filtra: so a propria devolucao volta (as de outra filial/contrato ficam de fora)
        org.mockito.kotlin.whenever(creditNotes.get(any<Filter>())).thenReturn(odata(1))
        estorno(linhasOk).validarAntesDeEstornar(devolucao, listOf(1))
        val cap = argumentCaptor<Filter>()
        verify(creditNotes).get(cap.capture())
        val filtro = cap.firstValue.toString()
        assertTrue(filtro.contains("DocNum") && filtro.contains("U_venda_futura") && filtro.contains("BPL_IDAssignedToInvoice"), filtro)
        // devolucao cancelada com a mesma chave tambem conta: sem filtro de Cancelled
        assertTrue(!filtro.contains("Cancelled"), filtro)
    }

    @Test
    fun `estornar do controller nao le devolucoes nem aplica a guarda`() {
        runCatching { estorno().estornarComDecisao(devolucao, listOf(1)) }
        verify(creditNotes, never()).get(any<Filter>())
    }

    private val vfdvAberto = listOf(aberto("VFDV", 1549985, 0, "1.1.2", "10.00", "0"), aberto("VFDV", 1549985, 1, ctrl, "0", "10.00"))

    @Test
    fun `VFDV aberto sem VFET fica pendente e retry ja acertado completa`() {
        val s1 = estorno(vfdvAberto)
        assertThrows<Exception> { s1.conciliarDevolucao(devolucao, vfdv(s1.memoVfdv(devolucao), 2), listOf(1)) }
        verify(reconService, never()).save(anyOrNull())
        val s2 = estorno(listOf())
        assertEquals(0, s2.conciliarDevolucao(devolucao, vfdv(s2.memoVfdv(devolucao), 2), listOf(1)))
    }

    @Test
    fun `NF ambigua nao concilia`() {
        val s = estorno(linhasOk + aberto("NF_AMBIGUA", 1, 0, "", "0", "0"))
        assertThrows<Exception> { s.conciliarDevolucao(devolucao, vfdv(s.memoVfdv(devolucao), 2), listOf(1)) }
        verify(reconService, never()).save(anyOrNull())
    }

    @Test
    fun `devolucao parcial de 40 com VFET do cliente ja quitado fica pendente sem gravar`() {
        val rows = listOf(
            aberto("VFET", 11, 1, ctrl, "100.00", "0"),
            aberto("VFDV", 1549985, 0, "1.1.2", "40.00", "0"), aberto("VFDV", 1549985, 1, ctrl, "0", "40.00"),
        )
        val s = estorno(rows)
        assertThrows<Exception> { s.conciliarDevolucao(devolucao, vfdv(s.memoVfdv(devolucao), 2), listOf(1)) }
        verify(reconService, never()).save(anyOrNull())
    }

    @Test
    fun `retry com so o ramo controle pendente e coberto conclui`() {
        val rows = listOf(
            aberto("VFET", 11, 1, ctrl, "100.00", "0"),
            aberto("VFDV", 1549985, 1, ctrl, "0", "40.00"),
        )
        val s = estorno(rows)
        assertEquals(1, s.conciliarDevolucao(devolucao, vfdv(s.memoVfdv(devolucao), 2), listOf(1)))
        verify(reconService, times(1)).save(anyOrNull())
    }
}
