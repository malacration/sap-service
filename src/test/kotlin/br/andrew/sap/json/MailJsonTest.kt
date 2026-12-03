package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.services.integracao.EmailAdrres
import tools.jackson.module.kotlin.jacksonTypeRef
import org.junit.jupiter.api.Test

class MailJsonTest {

    @Test
    fun test(){
        val mapper = JacksonMappers.kotlin()
        val obj = mapper.readValue(json, jacksonTypeRef<EmailAdrres>())
    }

    val json = "{ \"email\": \"windson@windson\", \"name\": \"windson\", \"type\": \"DEFAULT\"}"
}
