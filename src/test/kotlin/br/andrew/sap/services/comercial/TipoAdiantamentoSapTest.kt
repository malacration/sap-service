package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TipoAdiantamentoSapTest {
    private fun response(json: String) = OData(linkedMapOf("value" to json))

    @Test
    fun `somente tipo de fatura explicito e aceito`() {
        assertTrue(adiantamentoEhFatura(response("""{"DownPaymentType":"dptInvoice"}""")))
        assertFalse(adiantamentoEhFatura(response("""{"DownPaymentType":"dptRequest"}""")))
        assertFalse(adiantamentoEhFatura(response("""{}""")))
        assertFalse(adiantamentoEhFatura(response("""{"DownPaymentType":null}""")))
    }
}
