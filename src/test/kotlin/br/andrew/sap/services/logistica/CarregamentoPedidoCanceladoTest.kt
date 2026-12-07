package br.andrew.sap.services.logistica

import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Product
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource

class CarregamentoPedidoCanceladoTest {

    private fun view(nome: String) = ClassPathResource("views/carregamento/$nome").inputStream.bufferedReader().readText()

    private fun pedido(cancelado: Cancelled?) = OrderSales("C1", "2026-12-01", listOf(Product("ITEM1", "10", "1").also { it.DocEntry = 1; it.LineNum = 0 })).also {
        it.DocEntry = "1"
        it.Cancelled = cancelado
    }

    @Test
    fun `pedido cancelado nao gera PATCH de liberacao`() {
        assertNull(CarregamentoService.liberacaoDoPedido(pedido(Cancelled.tYES)))
    }

    @Test
    fun `pedido nao cancelado limpa a ordem em todas as linhas`() {
        val upd = CarregamentoService.liberacaoDoPedido(pedido(Cancelled.tNO))!!
        assertEquals(1, upd.DocumentLines.size)
        assertNull(upd.DocumentLines[0].U_ORD_CARREGAMENTO)
    }

    @Test
    fun `pedido cancelado nao e vinculado a ordem`() {
        assertNull(CarregamentoService.vinculoDoPedido(pedido(Cancelled.tYES), "44"))
        assertEquals("44", CarregamentoService.vinculoDoPedido(pedido(Cancelled.tNO), "44")!!.DocumentLines[0].U_ORD_CARREGAMENTO)
    }

    private fun sql(nome: String) = view(nome).replace(Regex("\\s+"), " ")

    @Test
    fun `views que listam pedidos da ordem filtram so cancelado`() {
        mapOf("docentry-ordem-carregamento.sql" to "o.\"CANCELED\" = 'N'", "linhas-pedidos-ordem.sql" to "o.\"CANCELED\" = 'N'",
            "pedidoeestoque.sql" to "o.\"CANCELED\" = 'N'", "ord-carregamento.sql" to "\"T0\".\"CANCELED\" = 'N'").forEach { (nome, filtro) ->
            val texto = sql(nome)
            assertEquals(1, Regex("CANCELED").findAll(texto).count(), nome)
            assertTrue(texto.contains("AND $filtro"), nome)
            assertFalse(texto.contains("DocStatus"), nome)
        }
    }

    @Test
    fun `peso da ordem exclui cancelado e mantem o OR entre parenteses`() {
        val texto = sql("peso-ordem-carregamento.sql")
        assertTrue(texto.contains("WHERE \"DocEntry\" NOT IN (SELECT \"DocEntry\" FROM ORDR WHERE \"CANCELED\" = 'Y') AND (\"U_ORD_CARREGAMENTO\" = :p1 OR"), texto)
        assertTrue(texto.contains("OR \"U_ORD_CARREGAMENTO\" = :p20) GROUP BY"), texto)
        assertEquals(1, Regex("CANCELED").findAll(texto).count())
    }

    @Test
    fun `listas da ordem devolvem UsageName`() {
        assertTrue(sql("ord-carregamento.sql").contains("LEFT JOIN \"OUSG\" u ON u.\"ID\" = \"T1\".\"Usage\""))
        assertTrue(sql("ord-carregamento-faturas.sql").contains("LEFT JOIN \"OUSG\" u ON u.\"ID\" = i.\"Usage\""))
        listOf("ord-carregamento.sql", "ord-carregamento-faturas.sql").forEach { assertTrue(sql(it).contains("u.\"Usage\" AS \"UsageName\""), it) }
    }
}
