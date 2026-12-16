package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TipoAdiantamentoSapTest {
    private fun response(json: String) = OData(linkedMapOf("value" to json))
    private val completa = EvidenciaFaturaAdiantamento(transId = 99, lancamentoExiste = true, pago = true)
    private val nenhuma = EvidenciaFaturaAdiantamento(transId = null, lancamentoExiste = false, pago = false)

    @Test
    fun `a - tipo informado pelo Service Layer decide sozinho`() {
        assertTrue(adiantamentoEhFatura(response("""{"DownPaymentType":"dptInvoice"}"""), nenhuma, true))
        assertFalse(adiantamentoEhFatura(response("""{"DownPaymentType":"dptRequest"}"""), completa, true))
        assertFalse(adiantamentoEhFatura(response("""{"DownPaymentType":"outro"}"""), completa, true))
    }

    @Test
    fun `b - tipo ausente passa so com lancamento contabil existente e pagamento`() {
        assertTrue(adiantamentoEhFatura(response("""{}"""), completa, true))
        assertTrue(adiantamentoEhFatura(response("""{"DownPaymentType":null}"""), completa, true))
        assertTrue(adiantamentoEhFatura(response("""{"DownPaymentType":""}"""), completa, true))
    }

    @Test
    fun `c - tipo ausente sem toda a evidencia bloqueia`() {
        assertFalse(adiantamentoEhFatura(response("""{}"""), completa.copy(transId = null), true))
        assertFalse(adiantamentoEhFatura(response("""{}"""), completa.copy(lancamentoExiste = false), true))
        assertFalse(adiantamentoEhFatura(response("""{}"""), completa.copy(pago = false), true))
        assertFalse(adiantamentoEhFatura(response("""{}"""), nenhuma, true))
    }

    @Test
    fun `modo estrito - sem o fallback so o tipo explicito passa`() {
        assertFalse(adiantamentoEhFatura(response("""{}"""), completa, false))
        assertTrue(adiantamentoEhFatura(response("""{"DownPaymentType":"dptInvoice"}"""), completa, false))
    }
}
