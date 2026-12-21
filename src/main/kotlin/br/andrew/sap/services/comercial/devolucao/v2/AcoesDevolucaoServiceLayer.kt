package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.batch.BatchId
import br.andrew.sap.services.security.AuthService
import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate

/**
 * Acoes do Service Layer que a devolucao pelo portal poe no changeset (so o caminho; o lote e montado
 * pelo DevolucaoEntregaVendaFuturaService):
 *  - InternalReconciliationsService_Cancel: cancela uma conciliacao manual;
 *  - InvoicesService_Cancel2: cancela a nota (apropriacao) com DocDate = hoje. O Cancel nativo nao aceita
 *    data e lanca na data do original (mes fechado). Conferido em HMG em 2026-12-18 (FP2201): cancelamento
 *    datado de hoje de apropriacao de novembro (periodo C), com o SAP desfazendo a conciliacao do adiantamento.
 */
@Service
class AcoesDevolucaoServiceLayer(env: SapEnvrioment, rest: RestTemplate, auth: AuthService) {
    val cancelarConciliacao: EntitiesService<Any> = acao(env, rest, auth, "/b1s/v1/InternalReconciliationsService_Cancel")
    val cancelarNotaComData: EntitiesService<Any> = acao(env, rest, auth, "/b1s/v1/InvoicesService_Cancel2")

    companion object {
        fun corpoCancelarConciliacao(reconNum: Int) = mapOf("InternalReconciliationParams" to mapOf("ReconNum" to reconNum))
        fun corpoCancelarNota(docEntry: Int, data: String) = mapOf("Document" to mapOf("DocEntry" to docEntry, "DocDate" to data))

        private fun acao(env: SapEnvrioment, rest: RestTemplate, auth: AuthService, caminho: String) =
            object : EntitiesService<Any>(env, rest, auth) {
                override fun path() = caminho
            }
    }
}

/** PATCH das marcas da nota de entrega: com elas os dois schedules deixam a nota em paz. */
class MarcasNotaDevolucao(private val docEntry: Int) : BatchId {
    @get:JsonProperty("U_conciliar_automatico")
    val conciliarAutomatico = "0"

    @get:JsonProperty("U_vf_estornada")
    val estornada = "1"

    override fun getId() = docEntry.toString()
}
