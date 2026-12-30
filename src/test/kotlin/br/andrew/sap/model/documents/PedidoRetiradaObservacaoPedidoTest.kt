package br.andrew.sap.model.documents

import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.futura.ItemRetirada
import br.andrew.sap.model.sap.documents.futura.PedidoRetirada
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.infrastructure.odata.OData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
    fun `nota da ordem de carregamento nao deixa surrogate pela metade no segundo corte`() {
        val ordem = 19
        val baseadoEm = "Based On Sales Orders 79644."
        //Espaco do texto do meio em observacaoComOrdem: 254 - ordem - (" " + baseadoEm) - " ".
        val espacoNota = PedidoRetirada.LIMITE_COMMENTS - "Ordem de carregamento $ordem.".length - (baseadoEm.length + 1) - 1
        //O emoji cai exatamente no corte da nota: a metade alta na ultima posicao que cabe.
        val antes = espacoNota - 1 - (referencia.length + 3)
        val observacao = "y".repeat(antes) + "🚚 resto da observacao"

        //Pedido da retirada herda o Comments da cotacao; a nota pela ordem recompoe com a ordem na frente.
        val commentsPedido = cotacao(observacao).comments!!
        assertTrue(commentsPedido[espacoNota - 1].isHighSurrogate(), "o emoji precisa cruzar o corte da nota")
        val notaComments = CarregamentoService.observacaoComOrdem(ordem, commentsPedido, baseadoEm)

        assertEquals("Ordem de carregamento $ordem. $referencia - ${"y".repeat(antes)} $baseadoEm", notaComments)
        assertTrue(notaComments.length <= PedidoRetirada.LIMITE_COMMENTS)
        assertFalse(temSurrogateSolto(notaComments), notaComments)
        assertEquals(notaComments, String(notaComments.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    private fun temSurrogateSolto(texto: String) = texto.indices.any { i ->
        val c = texto[i]
        (c.isHighSurrogate() && (i + 1 >= texto.length || !texto[i + 1].isLowSurrogate())) ||
            (c.isLowSurrogate() && (i == 0 || !texto[i - 1].isHighSurrogate()))
    }

    @Test
    fun `Comments da retirada sai serializado como Comments para o Service Layer`() {
        val json = OData().mapper.writeValueAsString(cotacao("Obs do pedido"))
        assertTrue(json.contains("\"Comments\":\"$referencia - Obs do pedido\""), json)
    }
}
