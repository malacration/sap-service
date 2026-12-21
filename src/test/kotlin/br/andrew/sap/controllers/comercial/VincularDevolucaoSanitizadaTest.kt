package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.VincularDevolucao
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.devolucao.Reclassificacao
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

/**
 * A sanitizacao estorna o VFET e o VFEC da entrega juntos. Vincular depois uma devolucao avulsa a essa
 * nota nao pode escolher o lancamento estornado e postar um VFDV contra a redutora do cliente: para
 * antes de qualquer gravacao.
 */
class VincularDevolucaoSanitizadaTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val invoices = mock<InvoiceService>()
    private val creditNotes = mock<CreditNotesService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val journal = mock<JournalEntriesService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val controller = ContratoVendaFuturaController(contratos, mock(), mock(), invoices, creditNotes, mock(), mock(), mock(),
        mock(), mock(), mock(), estorno, journal, mock(), 9, mock(), mock(), mock(), mock()).also { it.conciliacaoDevolucaoEntrega = conciliacao }

    private fun odata(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(v)))
    private fun odataLista(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(v))))

    init {
        val contrato = Contrato(1, "C1", mutableListOf(Item("A", "Produto A", 1.0, 1.0, 1.0, 0.0, 0.0, "SC")), 45, "X", 2).also { it.DocEntry = 700 }
        val nota = Invoice("C1", null, listOf(Product("A", "3", "10").apply { LineNum = 0 }), "2").also {
            it.docEntry = 500; it.docNum = "3808"; it.U_venda_futura = 700; it.DocTotal = "30.00"
        }
        val devolucao = Invoice("C1", null, listOf(Product("A", "3", "10").apply { BaseType = 13; BaseEntry = 500; BaseLine = 0 }), "2").also {
            it.docEntry = 900; it.docNum = "77"; it.DocTotal = "30.00"
        }
        whenever(contratos.getById(700)).thenReturn(odata(contrato))
        whenever(creditNotes.get(any<Filter>())).thenReturn(odataLista(devolucao))
        whenever(creditNotes.getById(900)).thenReturn(odata(devolucao))
        whenever(invoices.getById(500)).thenReturn(odata(nota))
    }

    @Test fun `nota sanitizada sem reclassificacao ativa para antes de gravar`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenThrow(IllegalStateException("nao tem reclassificacao (VFET) ativa"))
        val erro = assertThrows<Exception> { controller.vincularDevolucao(700, VincularDevolucao(77, 500)) }
        assertTrue("única reclassificação (VFET) ativa" in erro.message!!, erro.message)
        verify(creditNotes, never()).update(any<String>(), any<String>())
        verify(estorno, never()).estornar(any(), any(), any())
        verifyNoInteractions(journal)
    }

    @Test fun `VFEC ativo sem apropriacao ativa tambem para`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenReturn(Reclassificacao(42, "VFEC"))
        val erro = assertThrows<Exception> { controller.vincularDevolucao(700, VincularDevolucao(77, 500)) }
        assertTrue("VFEC ativa" in erro.message!!, erro.message)
        verify(creditNotes, never()).update(any<String>(), any<String>())
        verify(estorno, never()).estornar(any(), any(), any())
    }
}
