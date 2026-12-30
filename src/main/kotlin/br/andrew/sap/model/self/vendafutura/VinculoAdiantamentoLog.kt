package br.andrew.sap.model.self.vendafutura

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
data class VinculoAdiantamentoLog(
    val Code: String,
    val U_Contrato: Int,
    val U_Tipo: String,
    val U_NovoEntry: Int?,
    val U_NovoNum: Int?,
    val U_NovoValor: BigDecimal?,
    val U_Antigos: String,
    val U_Saldo: BigDecimal,
    val U_Diferenca: BigDecimal,
    val U_Usuario: String,
    val U_UsuarioId: String,
    val U_Data: String,
    val U_Hora: String,
    val U_Devolucoes: String? = null,
)
