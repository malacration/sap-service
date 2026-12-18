package br.andrew.sap.model.sistema

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming

/** Registro de @LIB_DESCONTO (ver LiberacaoDescontoConfiguration). */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
data class LiberacaoDesconto(
    val Code: String,
    val Name: String,
    val U_regra: String,
    val U_tipoDoc: String,
    val U_docEntry: Int?,
    val U_cardCode: String,
    val U_filial: String?,
    val U_liberadoPor: String,
    val U_liberadoPorId: String,
    val U_solicitante: String,
    val U_solicitanteId: String,
    val U_criadoEm: String,
    val U_hora: String,
    val U_status: String,
    val U_itens: String,
    val U_tetoLiberado: Double? = null,
    val U_autorizacao: Int? = null,
)
