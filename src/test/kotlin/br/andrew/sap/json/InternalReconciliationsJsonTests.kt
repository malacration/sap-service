package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.comercial.InternalReconciliations
import br.andrew.sap.model.self.vendafutura.Contrato
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat

class InternalReconciliationsJsonTests {

    @Test
    fun test(){
        val mapper = JacksonMappers.kotlin()
        val internal = InternalReconciliations()
        val json = mapper.writeValueAsString(internal)
        println(json)
        Assertions.assertTrue(json.contains("{\"ReconDate\":"))
    }
}