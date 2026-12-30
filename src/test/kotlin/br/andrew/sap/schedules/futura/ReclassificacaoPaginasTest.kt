package br.andrew.sap.schedules.futura

import JournalEntry
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** O Service Layer devolve 20 notas por pagina: 20 que falham sempre nao podem esconder a entrega seguinte. */
class ReclassificacaoPaginasTest {
    private val invoices = mock<InvoiceService>()
    private val journal = mock<JournalEntriesService>()
    private val odbc = mock<OdbcClient>()
    private val schedule = ReclassificacaoEntregaVendaFuturaSchedule(
        mock(), mock(), mock(), journal, mock(), mock(), invoices, mock(), mock(), odbc, mock(),
        listOf(2), "VF-ITEM", 79, "2.1.1.01"
    )

    private fun pagina(numeros: IntRange, proxima: String?) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(numeros.map { n ->
        Invoice("C1", "2026-12-20", listOf(), "2").also {
            it.docEntry = n; it.docNum = n.toString(); it.U_venda_futura = 681; it.DocTotal = "146.00"; it.controlAccount = "1.1.2.01"
        }
    }))).also { if (proxima != null) it["odata.nextLink"] = proxima }

    @Test fun `reclassifica a entrega da segunda pagina mesmo com a primeira inteira falhando`() {
        val primeira = pagina(1..20, "Invoices?skip=20")
        val segunda = pagina(21..21, null)
        whenever(invoices.get(any<Filter>())).doReturn(primeira)
        whenever(invoices.next(any<OData>())).doReturn(segunda)
        whenever(invoices.getAll(eq(Invoice::class.java), any())).thenCallRealMethod()
        doAnswer { chamada ->
            val referencia = chamada.getArgument<Map<String, Any?>>(1)["referencia"].toString().toInt()
            if (referencia <= 20) throw IllegalStateException("falha da nota $referencia")
            QueryResponse(rows = listOf())
        }.whenever(odbc).consultar(any(), any(), any())

        schedule.execute()

        val lancamento = argumentCaptor<JournalEntry>()
        verify(journal).save(lancamento.capture())
        assertEquals("21", lancamento.firstValue.Reference)
        inOrder(invoices, odbc) {
            verify(invoices).next(any<OData>())
            verify(odbc, org.mockito.kotlin.times(21)).consultar(any(), any(), any())
        }
    }
}
