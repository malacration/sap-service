package br.andrew.sap.services.rastreio

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.LocalDateTime

/** Campos U_portal_* lidos de um documento. Documento antigo vem com tudo nulo. */
@JsonIgnoreProperties(ignoreUnknown = true)
class CamposPortal(
    @JsonProperty(CarimboPortal.CRIADO_POR) val criadoPor: String? = null,
    @JsonProperty(CarimboPortal.CRIADO_SAP) val criadoSap: String? = null,
    @JsonProperty(CarimboPortal.CRIADO_EMAIL) val criadoEmail: String? = null,
    @JsonProperty(CarimboPortal.CRIADO_EM) val criadoEm: String? = null,
    @JsonProperty(CarimboPortal.ALTERADO_POR) val alteradoPor: String? = null,
    @JsonProperty(CarimboPortal.ALTERADO_SAP) val alteradoSap: String? = null,
    @JsonProperty(CarimboPortal.ALTERADO_EMAIL) val alteradoEmail: String? = null,
    @JsonProperty(CarimboPortal.ALTERADO_EM) val alteradoEm: String? = null,
) {
    fun alteradoEm(): LocalDateTime? = alteradoEm?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
}
