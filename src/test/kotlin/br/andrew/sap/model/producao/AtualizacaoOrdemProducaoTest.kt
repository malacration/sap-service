package br.andrew.sap.model.producao

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * Corpo do PATCH /ordens-producao/{id}: lista branca de dois UDFs, chave ausente nao mexe, branco limpa.
 */
class AtualizacaoOrdemProducaoTest {

    private fun invalida(corpo: Map<String, Any?>?) =
        assertThrows(OrdemProducaoInvalidaException::class.java) { AtualizacaoOrdemProducao.de(corpo) }.message!!

    @Test
    fun `so o lote vai para o SAP quando so ele vem, aparado`() {
        assertEquals(mapOf("U_lote_producao" to "AVC007565"),
            AtualizacaoOrdemProducao.de(mapOf("U_lote_producao" to "  AVC007565 ")).paraSap())
    }

    @Test
    fun `so a validade vai para o SAP quando so ela vem`() {
        assertEquals(mapOf("U_validade_producao" to "2027-03-27"),
            AtualizacaoOrdemProducao.de(mapOf("U_validade_producao" to "2027-03-27")).paraSap())
    }

    @Test
    fun `29 de fevereiro so em ano bissexto`() {
        assertEquals(mapOf("U_validade_producao" to "2028-02-29"),
            AtualizacaoOrdemProducao.de(mapOf("U_validade_producao" to "2028-02-29")).paraSap())
        assertEquals("Validade inválida: use o formato AAAA-MM-DD.", invalida(mapOf("U_validade_producao" to "2027-02-29")))
    }

    @Test
    fun `branco ou null limpa o campo`() {
        val corpo = AtualizacaoOrdemProducao.de(mapOf("U_lote_producao" to "   ", "U_validade_producao" to null)).paraSap()
        assertEquals(mapOf("U_lote_producao" to null, "U_validade_producao" to null), corpo)
        assertEquals(mapOf("U_validade_producao" to null),
            AtualizacaoOrdemProducao.de(mapOf("U_validade_producao" to "")).paraSap())
    }

    @Test
    fun `lote com 20 caracteres passa e com 21 e recusado`() {
        assertEquals("A".repeat(20), AtualizacaoOrdemProducao.de(mapOf("U_lote_producao" to "A".repeat(20))).paraSap()["U_lote_producao"])
        assertEquals("Lote com mais de 20 caracteres.", invalida(mapOf("U_lote_producao" to "A".repeat(21))))
    }

    @Test
    fun `lote com caractere de controle e recusado`() {
        invalida(mapOf("U_lote_producao" to "AVC\n007"))
    }

    @Test
    fun `campo fora da lista branca e recusado, nunca repassado`() {
        assertEquals("Campo não editável na ordem de produção: ProductionOrderStatus.",
            invalida(mapOf("U_lote_producao" to "X", "ProductionOrderStatus" to "boposClosed")))
        invalida(mapOf("u_lote_producao" to "X"))
    }

    @Test
    fun `corpo vazio e recusado`() {
        invalida(null)
        invalida(mapOf())
    }

    @Test
    fun `valor que nao e texto e recusado`() {
        invalida(mapOf("U_lote_producao" to 7654))
        invalida(mapOf("U_validade_producao" to listOf("2027-03-27")))
    }

    @Test
    fun `validade fora do ISO ou inexistente e recusada`() {
        listOf("27/03/2027", "2027-3-27", "2027-02-30", "2027-02-31", "2027-02-29", "2027-04-31", "2027-13-01",
            "2027-03-27T00:00:00", "2027-03-27T00:00:00Z", "2027-03-27Tgarbage", "amanha").forEach {
            assertEquals("Validade inválida: use o formato AAAA-MM-DD.", invalida(mapOf("U_validade_producao" to it)), it)
        }
    }

    @Test
    fun `ano de digitacao pela metade e recusado`() {
        assertEquals("Validade inválida: ano 202.", invalida(mapOf("U_validade_producao" to "0202-03-27")))
        invalida(mapOf("U_validade_producao" to "3000-01-01"))
    }
}
