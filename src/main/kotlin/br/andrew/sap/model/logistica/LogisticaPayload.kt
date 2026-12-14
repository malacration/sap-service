package br.andrew.sap.model.logistica

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.serialization.Serializable

@Serializable
data class LogisticaPayload(
    val U_placa: String?,
    val U_motorista: String?,
    val U_capacidadeCaminhao: Double?,
    val U_transportadora: String?
) {
    //Chave ausente nao mexe no custo; null explicito limpa (o setter so roda quando a chave vem no JSON).
    @get:JsonProperty("U_custoFrete")
    @set:JsonProperty("U_custoFrete")
    var U_custoFrete: Double? = null
        set(valor) { field = valor; custoFreteEnviado = true }

    @get:JsonIgnore
    var custoFreteEnviado: Boolean = false
        private set
}
