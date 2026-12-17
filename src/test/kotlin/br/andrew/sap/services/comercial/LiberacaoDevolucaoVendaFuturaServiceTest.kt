package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.kotlin.*

class LiberacaoDevolucaoVendaFuturaServiceTest {
    private val invoices = mock<InvoiceService>()
    private val reconciliacoes = mock<InternalReconciliationsService>()
    private val service = LiberacaoDevolucaoVendaFuturaService(invoices, reconciliacoes)

    private fun nota(liberada: Int = 0, entrega: Int = 1) {
        val dados = linkedMapOf<String, Any?>(
            "CardCode" to "C1", "BPL_IDAssignedToInvoice" to "1", "Cancelled" to "tNO",
            "U_venda_futura" to 20, "U_entrega_vf" to entrega, "U_vf_estornada" to liberada)
        whenever(invoices.getById(30)).thenReturn(OData(linkedMapOf("value" to dados)))
    }

    @Test fun `falha no cancelamento nao marca nota como liberada`() {
        nota()
        whenever(reconciliacoes.reconciliacoesVfecNota(30)).thenReturn(listOf(RecomNum(9)))
        doThrow(IllegalStateException("SAP recusou")).whenever(reconciliacoes).serviceCancel(any())
        assertThrows(IllegalStateException::class.java) { service.liberar(30) }
        verify(invoices, never()).update(any(), any())
    }

    @Test fun `cancela numeros distintos e confirma ausencia antes de marcar nota`() {
        nota()
        whenever(reconciliacoes.reconciliacoesVfecNota(30)).thenReturn(
            listOf(RecomNum(9), RecomNum(9), RecomNum(10)), emptyList())
        assertEquals(listOf(9, 10), service.liberar(30).map { it.ReconNum })
        verify(reconciliacoes, times(2)).serviceCancel(any())
        verify(invoices).update(any(), eq("30"))
    }

    @Test fun `nota ja liberada sem conciliacao e idempotente`() {
        nota(liberada = 1)
        whenever(reconciliacoes.reconciliacoesVfecNota(30)).thenReturn(emptyList())
        assertEquals(emptyList<RecomNum>(), service.liberar(30))
        verify(invoices, never()).update(any(), any())
    }

    @Test fun `nota fora da entrega nao e alterada`() {
        nota(entrega = 0)
        assertThrows(IllegalArgumentException::class.java) { service.liberar(30) }
        verifyNoInteractions(reconciliacoes)
    }
}
