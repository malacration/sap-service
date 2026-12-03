package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class DownPaymentsToDrawJson {

    @Test
    fun teste(){
        val objeto = DownPaymentsToDraw().also {
            it.grossAmountToDraw = BigDecimal(100)
        }
        val mapper = JacksonMappers.kotlin()
        mapper.writeValueAsString(objeto)
    }
}