package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class AdiantamentoDisponivelTest {
    private fun linha(pago: String, apropriado: String, status: String = "C", devolvido: Int = 0, cancelado: String = "N") =
        AdiantamentoContrato(1, 1, "2027-01-01", BigDecimal("500"), cancelado, status, BigDecimal(pago), BigDecimal(apropriado), devolvido).disponivel().toInt()

    @Test
    fun `disponivel e o pago menos o usado em nota`() {
        assertEquals(300, linha("500", "200"))
        assertEquals(0, linha("500", "500"))
        assertEquals(100, linha("100", "0", status = "O"))
        assertEquals(0, linha("0", "0", status = "O"))
        // quitado por credito, sem recebimento
        assertEquals(500, linha("0", "0"))
        assertEquals(0, linha("500", "0", devolvido = 1))
        assertEquals(0, linha("0", "0", cancelado = "Y"))
    }
}
