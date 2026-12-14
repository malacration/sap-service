package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.self.vendafutura.Contrato
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat

class ContratoJsonTests {

    @Test
    fun test(){
        val mapper = JacksonMappers.kotlin()
        val contrato = Contrato(1,"code", mutableListOf(),666,"windson",2,100.0,SimpleDateFormat("dd/MM/yyyy").parse("05/08/1992"))
        val json = mapper.writeValueAsString(contrato)
        println(json)
        Assertions.assertTrue(json.contains("\"U_dataCriacao\":\"1992-08-05\""))
    }
}