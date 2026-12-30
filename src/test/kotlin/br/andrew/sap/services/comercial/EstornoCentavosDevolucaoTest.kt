package br.andrew.sap.services.comercial

import JournalEntry
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

/** VFDV da devolucao feita no SAP cujas partes passam da nota por arredondamento: 60 x 92,5555 devolvidos em 30 + 30. */
class EstornoCentavosDevolucaoTest {
    private val journals = mock<JournalEntriesService>()
    private val invoices = mock<InvoiceService>()
    private val odbc = mock<OdbcClient>()
    private val service = EstornoReclassificacaoVendaFuturaService(journals, mock(), invoices, mock(), mock(), 29, "adiantamento", "item",
        "controle", odbc)

    private fun linha(devolucao: Int, estornado: String, notas: Int = 1) =
        mapOf("Devolucao" to devolucao, "TotalNota" to "5553.330000", "Notas" to notas, "Estornado" to estornado)

    private fun vfdv(total: String, vararg linhas: Map<String, Any?>): Pair<Double, Double> {
        whenever(odbc.consultar(any(), any(), any())).doReturn(QueryResponse(rows = linhas.toList()))
        val lancado = argumentCaptor<JournalEntry>()
        whenever(journals.saveOrRecouverReference(lancado.capture(), eq(true))).thenAnswer { it.getArgument<JournalEntry>(0) }
        service.estornar(Invoice("C1", null, listOf(), "2").also {
            it.docEntry = 2; it.docNum = "11"; it.U_venda_futura = 658; it.DocTotal = total; it.controlAccount = "clientes"
        }, listOf(5, 5), semApropriacao = true)
        val linhasLancadas = lancado.lastValue.journalEntryLines
        return linhasLancadas.single { it.AccountCode == "clientes" }.debit to linhasLancadas.single { it.AccountCode == "controle" }.Credit
    }

    @Test
    fun `a ultima devolucao estorna so o que resta da reclassificacao`() {
        assertEquals(2776.66 to 2776.66, vfdv("2776.67", linha(1, "2776.67"), linha(2, "0")))
    }

    @Test
    fun `com duas devolucoes sem VFDV a primeira nao e limitada`() {
        assertEquals(2776.67 to 2776.67, vfdv("2776.67", linha(1, "0"), linha(2, "0")))
    }

    @Test
    fun `diferenca maior que centavos, devolucao de varias notas e devolucao avulsa usam o total`() {
        assertEquals(3000.0, vfdv("3000.00", linha(1, "2776.67"), linha(2, "0")).first)
        assertEquals(2776.67, vfdv("2776.67", linha(1, "2776.67"), linha(2, "0", notas = 2)).first)
        assertEquals(2776.67, vfdv("2776.67", linha(1, "2776.67")).first)
    }

    @Test
    fun `nota apropriada mantem o caminho antigo, sem limite`() {
        whenever(invoices.get(any<Filter>())).thenThrow(IllegalStateException("apropriacao consultada"))
        org.junit.jupiter.api.assertThrows<IllegalStateException> { service.estornar(Invoice("C1", null, listOf(), "2"), listOf(5)) }
        verifyNoInteractions(odbc)
    }
}
