package br.andrew.sap.schedules.futura

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.ResultadoRedutora
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate

/** Nota de entrega com devolucao nao e apropriada pelo total (consumiria adiantamento da mercadoria devolvida). */
class ConciliacaoEntregaComDevolucaoTest {

    private val journals = mock<JournalEntriesService>()
    private val invoices = mock<InvoiceService>()
    private val sobra = mock<SobraAdiantamentoVendaFuturaService>()
    private val odbc = mock<OdbcClient>()
    private val apropriacao = mock<ApropriacaoDevolucaoService>()
    private val trava = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true)
    private val schedule = ConciliacaoVendaFuturaSchedule(journals, invoices, sobra, mock(), listOf(2)).also {
        it.trava = trava; it.odbc = odbc; it.conciliacaoDevolucao = mock(); it.apropriacaoDevolucao = apropriacao
        it.integridade = mock()
    }

    private fun entrega(estornada: Int) = Invoice("C1", null, listOf(), "2").also {
        it.docEntry = 270040; it.docNum = "88001"; it.U_venda_futura = 658; it.U_vf_estornada = estornada
    }

    private fun cenario(estornada: Int): Invoice {
        val nota = entrega(estornada)
        val vfet = JournalEntry(listOf(JournalEntryLines("1.1.2.01", 0.0, 10.0, 2)), memoReclassificacaoEntrega(nota))
            .also { it.Reference = "88001"; it.JdtNum = 1525641; it.TransactionCode = "VFET" }
        whenever(journals.getAll(eq(JournalEntry::class.java), any())).doReturn(listOf(vfet))
        whenever(invoices.get(any<Filter>())).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(nota)))))
        whenever(invoices.getById(270040)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota))))
        whenever(journals.getById(1525641)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(vfet))))
        whenever(apropriacao.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doReturn(ResultadoRedutora())
        whenever(odbc.consultar(any(), any(), any())).doReturn(QueryResponse(rows = emptyList()))
        return nota
    }

    @Test
    fun `entrega com devolucao reapropria saldo em vez de ignorar`() {
        cenario(estornada = 1)
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { c -> br.andrew.sap.services.odbc.QueryResponse(rows =
            if ("UltimaDevolucao" in c.getArgument<String>(0)) listOf(mapOf<String, Any?>("UltimaDevolucao" to 900)) else listOf()) }
        schedule.execute()
        verify(sobra, never()).apropriar(any(), any())
        verify(apropriacao).fecharRedutora(any(), eq(1525641), eq("SAP-ORIN-900"), eq(emptyList()), eq("900"), any(), any())
    }

    @Test
    fun `entrega sem devolucao segue para a apropriacao`() {
        cenario(estornada = 0)
        schedule.execute()
        verify(sobra).apropriar(any(), any())
    }
}
