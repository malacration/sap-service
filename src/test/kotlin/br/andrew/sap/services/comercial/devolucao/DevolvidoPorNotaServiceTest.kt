package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class DevolvidoPorNotaServiceTest {
    private val odbc = mock<OdbcClient>()
    private val service = DevolvidoPorNotaService(odbc)

    private fun linha(nota: Int, faturado: Int, total: Int, copiado: Int = 0, conciliado: Int = 0,
                      voltou: Boolean = copiado + conciliado > 0, item: String = "A") = mapOf<String, Any?>(
        "Nota" to nota, "Item" to item, "Faturado" to "$faturado", "Copiado" to "$copiado", "Conciliado" to "$conciliado",
        "Voltou" to if (voltou) 1 else 0, "DevolvidoNoContrato" to "$total")

    private fun devolvido(vararg linhas: Map<String, Any?>): Map<Int, Map<String, Int>> {
        whenever(odbc.consultar(any(), eq(mapOf("contrato" to 1)), any())).thenReturn(QueryResponse(rows = linhas.toList()))
        return service.consultar(1).mapValues { (_, d) -> d.itens.associate { it.item to it.devolvido.toInt() } }
    }

    @Test fun `devolucao copiada fica na nota dela, e a parcial deixa saldo`() {
        assertEquals(mapOf(1 to mapOf("A" to 4), 2 to mapOf("A" to 0)), devolvido(linha(1, 10, 4, copiado = 4), linha(2, 10, 4)))
        val nota = service.consultar(1).getValue(1)
        assertEquals(6, nota.itens.single().disponivel.toInt())
        assertFalse(nota.completo)
    }

    @Test fun `100 - sem documento base vai para a nota conciliada com ela`() {
        assertEquals(mapOf(1 to mapOf("A" to 0), 2 to mapOf("A" to 1000)),
            devolvido(linha(1, 1000, 1000), linha(2, 1000, 1000, conciliado = 1000)))
        assertTrue(service.consultar(1).getValue(2).completo)
    }

    @Test fun `159 - lancada em dobro nao passa da nota que voltou`() {
        assertEquals(mapOf(1 to mapOf("A" to 311), 2 to mapOf("A" to 0)),
            devolvido(linha(1, 311, 622, copiado = 311), linha(2, 311, 622)))
        assertEquals(mapOf(1 to mapOf("A" to 311)), devolvido(linha(1, 311, 622, copiado = 622)))
    }

    @Test fun `sem vinculo nenhum so conta na nota marcada, depois das que tem vinculo`() {
        assertEquals(mapOf(1 to mapOf("A" to 5), 2 to mapOf("A" to 10), 3 to mapOf("A" to 0)),
            devolvido(linha(1, 10, 15, voltou = true), linha(2, 10, 15, conciliado = 10), linha(3, 10, 15)))
        // marcada sem devolucao no contrato: nada voltou
        assertEquals(mapOf(1 to mapOf("A" to 0)), devolvido(linha(1, 10, 0, voltou = true)))
    }

    @Test fun `cada item tem a sua conta, e a nota so esta completa com todos`() {
        assertEquals(mapOf(1 to mapOf("A" to 10, "B" to 1)),
            devolvido(linha(1, 10, 10, copiado = 10), linha(1, 5, 1, copiado = 1, item = "B")))
        assertFalse(service.consultar(1).getValue(1).completo)
    }

    @Test fun `valor ausente falha`() {
        assertThrows<IllegalArgumentException> { devolvido(linha(1, 10, 0) + ("Faturado" to null)) }
    }
}
