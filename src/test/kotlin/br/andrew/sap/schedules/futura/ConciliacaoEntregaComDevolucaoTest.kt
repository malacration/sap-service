package br.andrew.sap.schedules.futura

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** Nota de entrega com devolucao nao e apropriada pelo total (consumiria adiantamento da mercadoria devolvida). */
class ConciliacaoEntregaComDevolucaoTest {

    private val journals = mock<JournalEntriesService>()
    private val invoices = mock<InvoiceService>()
    private val sobra = mock<SobraAdiantamentoVendaFuturaService>()
    private val schedule = ConciliacaoVendaFuturaSchedule(journals, invoices, sobra, listOf(2))

    private fun entrega(estornada: Int) = Invoice("C1", null, listOf(), "2").also {
        it.docEntry = 270040; it.docNum = "88001"; it.U_venda_futura = 658; it.U_vf_estornada = estornada
    }

    private fun cenario(estornada: Int): Invoice {
        val nota = entrega(estornada)
        val vfet = JournalEntry(listOf(JournalEntryLines("1.1.2.01", 0.0, 10.0, 2)), memoReclassificacaoEntrega(nota))
            .also { it.Reference = "88001"; it.JdtNum = 1525641 }
        whenever(journals.getAll(eq(JournalEntry::class.java), any())).doReturn(listOf(vfet))
        whenever(invoices.get(any<Filter>())).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(nota)))))
        return nota
    }

    @Test
    fun `entrega com devolucao fica fora da apropriacao automatica`() {
        cenario(estornada = 1)
        schedule.execute()
        verify(sobra, never()).apropriar(any(), any())
    }

    @Test
    fun `entrega sem devolucao segue para a apropriacao`() {
        cenario(estornada = 0)
        schedule.execute()
        verify(sobra).apropriar(any(), any())
    }
}
