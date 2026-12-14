package br.andrew.sap.schedules.desonerado

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class FalhaAoCalcularDesonerado(){
    var comments = "O desconto precisa ser removido para o calculo funcionar adequadamente"
    var u_pedido_update = "0"
}