package br.andrew.sap.json.uzzipay

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.uzzipay.DataRetonroPixQrCode
import tools.jackson.module.kotlin.jacksonTypeRef
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

class ResponsePixQrCodeTest{


    @Test
    fun descerializacao(){
        val mapper = JacksonMappers.kotlin()
        val obj = mapper.readValue(json, jacksonTypeRef<DataRetonroPixQrCode>())
        Assertions.assertEquals("teste",obj.data.textContent)
    }
    val json = "{\n" +
            "   \"data\":{\n" +
            "      \"textContent\":\"teste\",\n" +
            "      \"link\":\"link\",\n" +
            "      \"reference\":\"ref\",\n" +
            "      \"image\":\"null\"\n" +
            "   }\n" +
            "}"
}