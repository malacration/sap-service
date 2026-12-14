package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.documents.futura.PedidoRetirada
import br.andrew.sap.services.integracao.EmailAdrres
import tools.jackson.module.kotlin.jacksonTypeRef
import org.junit.jupiter.api.Test

class PedidoRetiradaJsonTests {

    val json = "{\"dataEntrega\":\"2024-08-26\",\"docEntryVendaFutura\":42,\"itensRetirada\":[{\"itemCode\":\"PAC0000054\",\"quantity\":50,\"descricao\":\"OX CONFINAMENTO FINAL + GRANEL\"}]}"

    @Test
    fun test(){
        val mapper = JacksonMappers.kotlin()
        val obj = mapper.readValue(json, jacksonTypeRef<PedidoRetirada>())
    }


}