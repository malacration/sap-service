package br.andrew.sap.model.documents

import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.futura.ItemRetirada
import br.andrew.sap.model.sap.documents.futura.PedidoRetirada
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A retirada leva para Comments a observacao do pedido original, depois da referencia ao contrato. */
class PedidoRetiradaObservacaoPedidoTest {

    private val referencia = "Entrega de mercadoria ref a contrato Nº 161"

    private fun contrato(): Contrato {
        val item = Item("A", "", 10.0, 100.0, 10.0, 0.0, 0.0, "KG")
        item.LineId = 0
        return Contrato(1, "C0001", mutableListOf(item), 1, "", 2, 0.0).also { it.DocEntry = 161 }
    }

    private fun cotacao(observacaoPedido: String?) =
        PedidoRetirada(161, listOf(ItemRetirada("A", 10.0, 0)))
            .parse(contrato(), 17, "2026-10-20",
                Document("C0001", null, listOf(Product("A", "1", "1", 0)), "2").also { it.comments = observacaoPedido })

    @Test
    fun `com observacao no pedido Comments leva a referencia e a observacao`() {
        val cotacao = cotacao("  Entregar na fazenda Boa Vista, falar com Joao  ")

        assertEquals("$referencia - Entregar na fazenda Boa Vista, falar com Joao", cotacao.comments)
        assertEquals(referencia, cotacao.journalMemo)
        assertEquals(
            "Faturamento referente a entrega de mercadorias do contrato Nº 161, com referencia aos boletos do contrato.",
            cotacao.ClosingRemarks,
        )
    }

    @Test
    fun `sem observacao no pedido Comments fica so a referencia`() {
        listOf(null, "", "   \n ").forEach {
            val cotacao = cotacao(it)
            assertEquals(referencia, cotacao.comments)
            assertEquals(referencia, cotacao.journalMemo)
        }
    }

    @Test
    fun `observacao longa e cortada para caber nos 254 caracteres sem perder a referencia`() {
        val cotacao = cotacao("x".repeat(500))

        assertEquals(PedidoRetirada.LIMITE_COMMENTS, cotacao.comments!!.length)
        assertTrue(cotacao.comments!!.startsWith("$referencia - xxx"))
        assertEquals(referencia, cotacao.journalMemo)
    }

    @Test
    fun `corte nao deixa espaco no fim nem surrogate pela metade`() {
        val espaco = PedidoRetirada.LIMITE_COMMENTS - referencia.length - 3
        val retirada = PedidoRetirada(161, listOf())

        val comEspaco = retirada.observacaoComPedido(referencia, "y".repeat(espaco - 1) + " zzz")
        assertEquals("$referencia - ${"y".repeat(espaco - 1)}", comEspaco)

        val comEmoji = retirada.observacaoComPedido(referencia, "y".repeat(espaco - 1) + "🚚")
        assertEquals("$referencia - ${"y".repeat(espaco - 1)}", comEmoji)
        assertTrue(comEmoji.length <= PedidoRetirada.LIMITE_COMMENTS)
    }

    @Test
    fun `Comments da retirada sai serializado como Comments para o Service Layer`() {
        val json = ObjectMapper().registerKotlinModule().writeValueAsString(cotacao("Obs do pedido"))
        assertTrue(json.contains("\"Comments\":\"$referencia - Obs do pedido\""), json)
    }
}
