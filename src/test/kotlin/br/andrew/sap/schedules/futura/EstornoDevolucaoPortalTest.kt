package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.documents.CreditNotesService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

/**
 * A TN 88 (SBO_SP_VALIDACAO_VENDA_FUTURA) recusa ORIN incluida com U_conciliar_automatico = 0, entao a
 * devolucao do portal entra com 1 (conferido em HMG 2026-12-18). O VFDV e as conciliacoes sao da propria
 * operacao do portal: o estorno() nao pode lancar outro VFDV nem zerar a marca no meio dela.
 */
class EstornoDevolucaoPortalTest {

    private val creditNotes = mock<CreditNotesService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val schedule = ReclassificacaoEntregaVendaFuturaSchedule(
        mock(), mock(), mock(), mock(), creditNotes, mock(), mock(), mock(), estorno, mock(),
        listOf(11), "FIN0000002", 79, "2.1.2.001.00004"
    )

    private fun devolucao(operacao: String?) = Invoice("C1", null, listOf(Product("PAC0000099", "3", "0").also {
        it.BaseType = 13; it.BaseEntry = 273730; it.BaseLine = 0
    }), "11").also { it.docEntry = 326673; it.docNum = "3177"; it.U_venda_futura = 627; it.U_operacao_portal = operacao }

    private fun noSap(d: Invoice) {
        val json = OData().mapper.writeValueAsString(listOf(d))
        org.mockito.kotlin.whenever(creditNotes.get(any<Filter>())).doReturn(OData(linkedMapOf("value" to json)))
    }

    @Test
    fun `devolucao do portal fica com a operacao`() {
        noSap(devolucao("devolucao-entrega:273730:chave-0002"))
        schedule.estorno()
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test
    fun `devolucao feita no SAP segue no estorno`() {
        noSap(devolucao(null))
        schedule.estorno()
        verify(creditNotes).update(eq("{ \"U_conciliar_automatico\" : \"0\"}"), eq("326673"))
    }
}
