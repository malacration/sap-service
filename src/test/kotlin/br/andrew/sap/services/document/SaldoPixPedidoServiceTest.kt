package br.andrew.sap.services.document

import br.andrew.sap.model.comercial.PixRequestAdiantamento
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.services.comercial.PedidoRecusadoException
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.uzzipay.SaldoPixPedidoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class SaldoPixPedidoServiceTest {
    private val odbc = mock<OdbcClient>()
    private val service = SaldoPixPedidoService(odbc)

    @Test
    fun `abate somente o saldo dos adiantamentos do valor das linhas abertas`() {
        saldo("600.00", "240.00", "300.00")
        val atual = service.consultar(1)
        assertEquals(BigDecimal("1000.00"), atual.valorTotal)
        assertEquals(BigDecimal("600.00"), atual.valorEmAberto)
        assertEquals(BigDecimal("240.00"), atual.valorPago)
        assertEquals(BigDecimal("300.00"), atual.valorDisponivel)
        service.exigirDisponivel(1, pedido("299.90"))
        val erro = assertThrows<PedidoRecusadoException> { service.exigirDisponivel(1, pedido("300.01")) }
        assertTrue(erro.message.orEmpty().contains("300,00"))
    }

    @Test
    fun `saldo zerado ou valor fracionario de centavo nao permite emitir`() {
        saldo("100.00", "100.00", "100.00")
        assertThrows<PedidoRecusadoException> { service.exigirDisponivel(1, pedido("0.01")) }
        saldo("100.00", "0.00", "0.00")
        assertThrows<PedidoRecusadoException> { service.exigirDisponivel(1, pedido("0.001")) }
    }

    @Test
    fun `sem valor disponivel o motivo diz por que e a recusa repete`() {
        fun motivo(aberto: String, pago: String, comprometido: String): String? {
            saldo(aberto, pago, comprometido)
            // o NumberFormat separa o R$ do valor com um espaco que nao quebra a linha
            return service.consultar(1).motivo?.replace('\u00a0', ' ')
        }
        assertEquals(null, motivo("600.00", "0.00", "599.99"))
        assertEquals("Este pedido não tem mais valor a faturar: já foi todo faturado, encerrado ou cancelado.", motivo("0", "0", "0"))
        assertEquals("Este pedido já está todo pago: há R$ 600,00 em adiantamentos pagos e ainda não usados em nota, para R$ 600,00 em aberto.",
            motivo("600.00", "600.00", "600.00"))
        val coberto = "O valor em aberto deste pedido já está coberto por um adiantamento que aguarda pagamento. " +
            "Para gerar outro PIX, solicite ao financeiro o cancelamento desse adiantamento."
        assertEquals(coberto, motivo("600.00", "200.00", "600.00"))
        assertEquals(coberto, assertThrows<PedidoRecusadoException> { service.exigirDisponivel(1, pedido("0.01")) }.message)
    }

    @Test
    fun `entrega de contrato nao tem valor disponivel e a recusa manda para o PIX do contrato`() {
        saldo("600.00", "0.00", "0.00", contrato = "77", entregaVf = "1")
        val atual = service.consultar(1)
        assertEquals(BigDecimal("0.00"), atual.valorDisponivel)
        assertEquals(BigDecimal("600.00"), atual.valorEmAberto)
        val erro = assertThrows<PedidoRecusadoException> { service.exigirDisponivel(1, pedido("0.01")) }
        assertEquals("Este pedido é uma entrega do contrato de venda futura 77 e não pode ter PIX próprio. Gere o PIX pela tela do contrato.", erro.message)

        listOf("77" to "0", "0" to "1").forEach { (contrato, entrega) ->
            saldo("600.00", "0.00", "0.00", contrato, entrega)
            assertEquals(BigDecimal("0.00"), service.consultar(1).valorDisponivel)
            assertTrue(assertThrows<PedidoRecusadoException> { service.exigirDisponivel(1, pedido("0.01")) }.message.orEmpty().contains("tela do contrato"))
        }
    }

    private fun saldo(aberto: String, pago: String, comprometido: String, contrato: String = "0", entregaVf: String = "0") {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(mapOf(
            "ValorEmAberto" to aberto, "ValorPago" to pago, "ValorComprometido" to comprometido,
            "ValorTotal" to "1000.00", "CardCode" to "TEST", "BPLId" to 1,
            "Contrato" to contrato, "EntregaVF" to entregaVf,
        ))))
    }

    private fun pedido(valor: String) = PixRequestAdiantamento("TEST", BigDecimal(valor), 1, 1, DocumentTypes.oOrders)
}
