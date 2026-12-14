package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.entity.FieldMd
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

class FieldMdJsonTest {

    @Test
    fun test(){
        val mapper = JacksonMappers.kotlin()
        val teste = mapper.writeValueAsString(FieldMd("windson","deswindson","table"))
        Assertions.assertTrue(teste.contains("\"Type\":\"db_Alpha\""))
    }
}
