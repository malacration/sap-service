package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.devolucao.Reclassificacao
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Devolucao lancada no SAP de uma entrega sem apropriacao: o VFDV vai contra o VFET. Se a sanitizacao ja
 * estornou o VFET (ou a entrega nunca foi reclassificada), o estorno() nao lanca nada e a ORIN fica com a
 * marca para nova tentativa.
 */
class EstornoEntregaSanitizadaTest {
    private val creditNotes = mock<CreditNotesService>()
    private val invoices = mock<InvoiceService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val schedule = ReclassificacaoEntregaVendaFuturaSchedule(
        mock(), mock(), mock(), mock(), creditNotes, mock(), invoices, mock(), estorno, mock(),
        listOf(11), "FIN0000002", 79, "2.1.2.001.00004"
    ).also { it.conciliacaoDevolucao = conciliacao }

    private fun odata(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(v)))

    init {
        val devolucao = Invoice("C1", null, listOf(Product("PAC0000099", "3", "0").also {
            it.BaseType = 13; it.BaseEntry = 273730; it.BaseLine = 0
        }), "11").also { it.docEntry = 326673; it.docNum = "3177"; it.U_venda_futura = 627 }
        val pagina = odata(listOf(devolucao))
        whenever(creditNotes.get(any<Filter>())).doReturn(pagina)
        whenever(creditNotes.getAllNextBy(any(), eq(Invoice::class.java))).doAnswer { pagina.tryGetValues(Invoice::class.java) }
        whenever(estorno.baseInvoiceEntriesFromDevolucao(any())).doReturn(listOf(273730))
        whenever(invoices.getById(273730)).doReturn(odata(Invoice("C1", null, listOf(), "11").also { it.docEntry = 273730; it.docNum = "3808" }))
    }

    @Test fun `entrega sanitizada nao recebe VFDV`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenThrow(IllegalStateException("nao tem reclassificacao (VFET) ativa"))
        schedule.estorno()
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test fun `entrega com VFET ativo segue no estorno`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenReturn(Reclassificacao(42, "VFET"))
        schedule.estorno()
        verify(estorno).estornar(any(), eq(listOf(273730)), any())
        verify(creditNotes).update(eq("{ \"U_conciliar_automatico\" : \"0\"}"), eq("326673"))
    }
}
