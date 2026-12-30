package br.andrew.sap.model.self.vendafutura

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.TaxExtension
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonTypeRef

/** RDR12.Incoterms e NVARCHAR com lixo antigo ('9d', '9,', 'O', '00'...): nunca derruba, vira INDEFINIDO. */
class TipoFreteIncotermsTest {

    @Test
    fun `texto depois do trim - 9 retirada, 0 a 8 entrega, resto indefinido`() {
        assertEquals(TipoFrete.RETIRADA, TipoFrete.doIncoterms("9"))
        assertEquals(TipoFrete.RETIRADA, TipoFrete.doIncoterms(" 9 "))
        assertEquals(TipoFrete.ENTREGA, TipoFrete.doIncoterms("0"))
        assertEquals(TipoFrete.ENTREGA, TipoFrete.doIncoterms("1 "))
        assertEquals(TipoFrete.ENTREGA, TipoFrete.doIncoterms("8"))
        listOf(null, "", "  ", "9d", "9,", "O", "00", "01", "99", "-1").forEach {
            assertEquals(TipoFrete.INDEFINIDO, TipoFrete.doIncoterms(it), "'$it'")
        }
    }

    @Test
    fun `inteiro segue a mesma regra do texto`() {
        assertEquals(TipoFrete.RETIRADA, TipoFrete.doIncoterms(9))
        assertEquals(TipoFrete.ENTREGA, TipoFrete.doIncoterms(0))
        assertEquals(TipoFrete.INDEFINIDO, TipoFrete.doIncoterms(null as Int?))
        assertEquals(TipoFrete.INDEFINIDO, TipoFrete.doIncoterms(99))
    }

    private fun pedido(incoterms: String): OrderSales {
        val json = """{"value":[{"DocEntry":1,"CardCode":"C0001","DocDate":"2026-12-17","DocumentLines":[],
            "TaxExtension":{"Incoterms":$incoterms,"Carrier":"T1"}}]}"""
        return JacksonMappers.kotlin().readValue(json, jacksonTypeRef<OData>()).tryGetValues<OrderSales>().single()
    }

    @Test
    fun `leitura do pedido nao quebra com Incoterms sujo`() {
        mapOf("\"9d\"" to null, "\"9,\"" to null, "\"O\"" to null, "\"00\"" to null, "null" to null,
            "\"9\"" to 9, "\" 0 \"" to 0, "9" to 9, "1" to 1).forEach { (bruto, esperado) ->
            val p = pedido(bruto)
            assertEquals(esperado, p.incotermsEfetivo(), bruto)
            assertEquals("T1", p.TaxExtension?.Carrier, "o resto do TaxExtension continua lido ($bruto)")
        }
        assertEquals(TipoFrete.INDEFINIDO, TipoFrete.doIncoterms(pedido("\"9d\"").incotermsEfetivo()))
        assertEquals(TipoFrete.RETIRADA, TipoFrete.doIncoterms(pedido("\"9\"").incotermsEfetivo()))
    }

    @Test
    fun `so texto e tolerado - outro tipo de JSON continua falhando`() {
        listOf("true", "false", "9.5", "9.0", "{}", "{\"a\":9}", "[]", "[9]").forEach { bruto ->
            assertThrows<tools.jackson.databind.DatabindException>("Incoterms $bruto deveria falhar") { pedido(bruto) }
        }
    }

    @Test
    fun `Incoterms sujo lido como null nao volta no PATCH`() {
        val json = JacksonMappers.kotlin().writeValueAsString(TaxExtension(Incoterms = null, Carrier = "T1"))
        assertFalse(json.contains("Incoterms"), json)
        assertNull(TaxExtension().Incoterms)
    }
}
