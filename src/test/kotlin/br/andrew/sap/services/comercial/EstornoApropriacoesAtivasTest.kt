package br.andrew.sap.services.comercial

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
    fun `apropriacoes filtra so as ativas pelo CancelStatus`() {
        val invoices = mock<InvoiceService> {
            on { get(any<Filter>()) } doReturn OData(linkedMapOf("value" to listOf<Any>()))
        }
        val service = EstornoReclassificacaoVendaFuturaService(
            mock<JournalEntriesService>(), mock<InternalReconciliationsService>(), invoices,
            mock<CreditNotesService>(), mock<DownPaymentService>(), 29, "2.1.2.001.00001", "FIN0000002", "2.1.2.001.00004",
        )

        assertTrue(service.apropriacoes(listOf(273617)).isEmpty())

        val filtro = argumentCaptor<Filter>()
        verify(invoices).get(filtro.capture())
        assertEquals(
            "\$filter=U_TX_DocEntryRef eq 273617 and SequenceCode eq 29 and CancelStatus eq 'csNo'",
            filtro.firstValue.toString(),
        )
    }
}
