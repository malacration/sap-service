package br.andrew.sap.services.comercial

import org.mockito.kotlin.doAnswer
import JournalEntry
import JournalEntryLines

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.journal.JournalEntriesService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify

/**
 * A apropriação cancelada (csYes) e o documento de cancelamento (csCancellation) copiam
 * U_TX_DocEntryRef e SequenceCode. Sem o filtro de CancelStatus, a entrega cuja apropriação foi
 * desfeita (devolução v2) cairia no caminho antigo do estornar: VFDV contra o adiantamento e um
 * ODPI novo, creditando o cliente duas vezes.
 */
class EstornoApropriacoesAtivasTest {

    @Test
    fun `arou legado ambiguo bloqueia antes de gravar vfdv`() {
        val invoices = mock<InvoiceService>()
        val journal = mock<JournalEntriesService>()
        val apropriacao = br.andrew.sap.model.sap.documents.Invoice("C1", null, listOf(), "2").also { it.docNum = "42" }
        val legacy = JournalEntry(listOf(JournalEntryLines("conta", 1.0, 0.0, 2)),
            "Baixa adiantamento com devolucao. venda futura [658]. NF Num 42")
        org.mockito.kotlin.whenever(invoices.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to listOf(apropriacao))))
        org.mockito.kotlin.whenever(journal.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to listOf(legacy))))
        val service = EstornoReclassificacaoVendaFuturaService(journal, mock(), invoices, mock(), mock(), 29, "conta", "item", "controle", mock())
        val devolucao = br.andrew.sap.model.sap.documents.Invoice("C1", null, listOf(), "2").also {
            it.docEntry = 1; it.docNum = "10"; it.U_venda_futura = 658
        }
        org.junit.jupiter.api.assertThrows<IllegalStateException> { service.estornar(devolucao, listOf(5)) }
        org.mockito.kotlin.verify(journal, org.mockito.kotlin.never()).saveOrRecouverReference(any(), org.mockito.kotlin.any())
    }

    @Test
    fun `duas devolucoes da mesma apropriacao geram arous independentes`() {
        val invoices = mock<InvoiceService>()
        val journals = mock<JournalEntriesService>()
        val adiantamentos = mock<DownPaymentService>()
        val recons = mock<InternalReconciliationsService>()
        val apropriacao = br.andrew.sap.model.sap.documents.Invoice("C1", null, listOf(), "2").also { it.docNum = "42" }
        val adiantamento = br.andrew.sap.model.sap.documents.DownPayment("C1", null, listOf(), "2").also {
            it.docEntry = 90; it.docNum = "90"; it.TransNum = 900; it.DocTotal = "10.00"
        }
        fun dado(valor: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(valor)))
        org.mockito.kotlin.whenever(invoices.get(any<Filter>())).thenReturn(dado(listOf(apropriacao)))
        org.mockito.kotlin.whenever(journals.get(any<Filter>())).thenReturn(dado(emptyList<Any>()))
        org.mockito.kotlin.whenever(adiantamentos.get(any<Filter>())).thenReturn(dado(listOf(adiantamento)))
        val captor = argumentCaptor<JournalEntry>()
        org.mockito.kotlin.whenever(journals.saveOrRecouverReference(captor.capture(), org.mockito.kotlin.eq(true))).thenAnswer {
            it.getArgument<JournalEntry>(0).also { lancamento ->
                lancamento.JdtNum = 100 + captor.allValues.size
                lancamento.journalEntryLines.forEachIndexed { index, linha -> linha.Line_ID = index }
            }
        }
        val service = EstornoReclassificacaoVendaFuturaService(journals, recons, invoices, mock(), adiantamentos,
            29, "adiantamento", "item", "controle", mock())
        fun devolucao(entry: Int, numero: String) = br.andrew.sap.model.sap.documents.Invoice("C1", null, listOf(), "2").also {
            it.docEntry = entry; it.docNum = numero; it.U_venda_futura = 658; it.DocTotal = "10.00"; it.controlAccount = "clientes"
        }
        service.estornar(devolucao(1, "10"), listOf(5))
        service.estornar(devolucao(2, "11"), listOf(5))
        val arous = captor.allValues.filter { it.TransactionCode == "AROU" }
        assertEquals(listOf("10", "11"), arous.map { it.Reference })
        org.junit.jupiter.api.Assertions.assertNotEquals(arous[0].memo, arous[1].memo)
        verify(recons, org.mockito.kotlin.times(2)).save(any())
    }

    @Test
    fun `duas devolucoes parciais da mesma apropriacao geram chaves AROU distintas`() {
        val service = EstornoReclassificacaoVendaFuturaService(mock(), mock(), mock(), mock(), mock(), 29, "conta", "item", "controle", mock())
        fun devolucao(entry: Int, numero: String) = br.andrew.sap.model.sap.documents.Invoice("C1", null, listOf(), "2").also {
            it.docEntry = entry; it.docNum = numero; it.U_venda_futura = 658
        }
        val primeiro = service.arouDaDevolucao(devolucao(1, "10"), emptyList())
        val segundo = service.arouDaDevolucao(devolucao(2, "10"), emptyList())
        assertEquals("10", primeiro.Reference)
        assertEquals("10", segundo.Reference)
        org.junit.jupiter.api.Assertions.assertNotEquals(primeiro.memo, segundo.memo)
    }

    @Test
    fun `apropriacoes filtra so as ativas pelo CancelStatus`() {
        val invoices = mock<InvoiceService> {
            on { get(any<Filter>()) } doReturn OData(linkedMapOf("value" to listOf<Any>()))
        }
        val service = EstornoReclassificacaoVendaFuturaService(
            mock<JournalEntriesService>(), mock<InternalReconciliationsService>(), invoices,
            mock<CreditNotesService>(), mock<DownPaymentService>(), 29, "2.1.2.001.00001", "FIN0000002", "2.1.2.001.00004", mock(),
        )

        assertTrue(service.apropriacoes(listOf(273617)).isEmpty())

        val filtro = argumentCaptor<Filter>()
        verify(invoices).get(filtro.capture())
        assertEquals(
            "\$filter=U_TX_DocEntryRef eq 273617 and SequenceCode eq 29 and CancelStatus eq 'csNo'",
            filtro.firstValue.toString(),
        )
    }

    private fun dado(valor: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(valor)))
    private fun nota(entry: Int, numero: String) = br.andrew.sap.model.sap.documents.Invoice("C1", null, listOf(), "2").also {
        it.docEntry = entry; it.docNum = numero; it.U_venda_futura = 658; it.DocTotal = "10.00"; it.controlAccount = "clientes"
    }

    /** Devolucao 1 da apropriacao 42 (DocEntry 7), com o AROU antigo 500 no caminho quando [donasDoLegado] nao e nulo. */
    private fun estornar(recons: InternalReconciliationsService, donasDoLegado: List<Int>? = null): JournalEntriesService {
        val legado = JournalEntry(listOf(JournalEntryLines("conta", 1.0, 0.0, 2)),
            "Baixa adiantamento com devolucao. venda futura [658]. NF Num 42").also { it.JdtNum = 500 }
        val adiantamento = br.andrew.sap.model.sap.documents.DownPayment("C1", null, listOf(), "2").also {
            it.docEntry = 90; it.docNum = "90"; it.TransNum = 900; it.DocTotal = "10.00"
        }
        val invoices = mock<InvoiceService> { on { get(any<Filter>()) } doReturn dado(listOf(nota(7, "42"))) }
        val adiantamentos = mock<DownPaymentService> { on { get(any<Filter>()) } doReturn dado(listOf(adiantamento)) }
        val odbc = mock<br.andrew.sap.services.odbc.OdbcClient> {
            on { consultar(any(), org.mockito.kotlin.eq(mapOf("arou" to 500, "apropriacao" to 7)), any()) } doReturn
                br.andrew.sap.services.odbc.QueryResponse(rows = donasDoLegado.orEmpty().map { mapOf("Devolucao" to it) })
        }
        val journals = mock<JournalEntriesService> {
            on { get(any<Filter>()) } doReturn dado(if (donasDoLegado == null) emptyList<Any>() else listOf(legado))
            on { saveOrRecouverReference(any(), any()) } doAnswer {
                it.getArgument<JournalEntry>(0).also { l ->
                    l.JdtNum = if (l.TransactionCode == "AROU") 700 else 600
                    l.journalEntryLines.forEachIndexed { i, linha -> linha.Line_ID = i }
                }
            }
        }
        try {
            EstornoReclassificacaoVendaFuturaService(journals, recons, invoices, mock(), adiantamentos, 29, "adiantamento", "item",
                "controle", odbc).estornar(nota(1, "10"), listOf(5))
        } catch (e: IllegalStateException) {
            verify(journals, org.mockito.kotlin.never()).saveOrRecouverReference(any(), any())
            throw e
        }
        return journals
    }

    @Test
    fun `nova tentativa nao concilia de novo o adiantamento com o AROU`() {
        val recons = mock<InternalReconciliationsService> {
            on { reconciliacaoEntre(90, 203, 700, 30) } doReturn listOf(br.andrew.sap.services.financeiro.RecomNum(1))
        }
        estornar(recons)
        verify(recons, org.mockito.kotlin.never()).save(any())
    }

    @Test
    fun `primeira tentativa concilia o adiantamento com o AROU`() {
        val recons = mock<InternalReconciliationsService>()
        estornar(recons)
        verify(recons).reconciliacaoEntre(90, 203, 700, 30)
        verify(recons).save(any())
    }

    @Test
    fun `AROU antigo comprovado de outra devolucao da nota nao bloqueia a nova`() {
        val recons = mock<InternalReconciliationsService>()
        estornar(recons, donasDoLegado = listOf(3))
        verify(recons).save(any())
    }

    @Test
    fun `AROU antigo sem dona ou desta devolucao continua bloqueando`() {
        listOf(listOf(), listOf(1), listOf(3, 1)).forEach { donas ->
            org.junit.jupiter.api.assertThrows<IllegalStateException>("$donas") { estornar(mock(), donasDoLegado = donas) }
        }
    }
}
