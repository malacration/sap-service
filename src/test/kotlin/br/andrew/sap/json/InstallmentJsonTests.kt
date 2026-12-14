package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.infrastructure.odata.OData
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.jacksonTypeRef
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import java.util.*

class InstallmentJsonTests {


    @Test
    fun teste() {
        val json = "{\"DueDate\":\"2025-01-15\",\"Total\":1200}"
        val mapper = JacksonMappers.jackson2Builder()
            .addModule(KotlinModule.Builder().build())
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build()
        val obj = mapper.readValue(json, jacksonTypeRef<Installment>())
        println(obj)
        Assertions.assertEquals("2025-01-15", obj.dueDate.toString())
    }

    @Test
    fun dataWithTz() {
        val json = "{\"DueDate\":\"2025-03-05T00:00:00Z\",\"Total\":1200}"
        val mapper = JacksonMappers.jackson2Builder()
            .addModule(KotlinModule.Builder().build())
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build()
        val obj = mapper.readValue(json, jacksonTypeRef<Installment>())
        println(obj)
        Assertions.assertEquals("2025-03-05", obj.dueDate.toString())

    }
}