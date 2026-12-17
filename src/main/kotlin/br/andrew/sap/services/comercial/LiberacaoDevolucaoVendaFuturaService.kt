package br.andrew.sap.services.comercial

import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import org.springframework.stereotype.Service

@Service
class LiberacaoDevolucaoVendaFuturaService(
    private val invoices: InvoiceService,
    private val reconciliacoes: InternalReconciliationsService,
) {
    fun liberar(docEntry: Int): List<RecomNum> {
        val nota = invoices.getById(docEntry).tryGetValue<Invoice>()
        require(nota.U_entrega_vf == 1 && (nota.U_venda_futura ?: 0) > 0 && nota.Cancelled == Cancelled.tNO) {
            "A nota não é uma entrega ativa de venda futura."
        }
        val pendentes = reconciliacoes.reconciliacoesVfecNota(docEntry).distinctBy { it.ReconNum }
        if (pendentes.isEmpty()) {
            if (nota.U_vf_estornada == 1) return emptyList()
            error("Nenhuma conciliação VFEC ativa foi encontrada; confira a nota antes de liberar a devolução.")
        }
        check(nota.U_vf_estornada != 1) { "A nota está marcada como liberada, mas ainda possui conciliação VFEC ativa." }
        pendentes.forEach { numero ->
            reconciliacoes.serviceCancel("{ \"InternalReconciliationParams\": { \"ReconNum\": ${numero.ReconNum} } }")
        }
        check(reconciliacoes.reconciliacoesVfecNota(docEntry).isEmpty()) {
            "A conciliação VFEC permanece ativa; a nota não foi liberada."
        }
        invoices.update("{ \"U_conciliar_automatico\" : \"0\", \"U_vf_estornada\" : \"1\"}", docEntry.toString())
        return pendentes
    }
}
