package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesvinculoAdiantamentoJsonTest {
    @Test
    fun `patch inclui explicitamente o campo de contrato nulo`() {
        val json = JacksonMappers.kotlin().writeValueAsString(DownPaymentUnsetVendaFutura("42"))
        val tree = JacksonMappers.kotlin().readTree(json)
        assertTrue(tree.has("U_venda_futura"))
        assertTrue(tree.get("U_venda_futura").isNull)
        assertEquals("42", DownPaymentUnsetVendaFutura("42").getId())
    }
}
