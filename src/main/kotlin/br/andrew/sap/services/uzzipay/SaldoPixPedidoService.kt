package br.andrew.sap.services.uzzipay

import br.andrew.sap.model.comercial.PixRequestAdiantamento
import br.andrew.sap.services.comercial.PedidoRecusadoException
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

data class SaldoPixPedido(
    val valorTotal: BigDecimal,
    val valorPago: BigDecimal,
    val valorEmAberto: BigDecimal,
    val valorDisponivel: BigDecimal,
    /** Por que não há valor disponível, para mostrar na tela. Nulo quando há. */
    val motivo: String? = null
)

@Service
class SaldoPixPedidoService(private val odbc: OdbcClient) {
    fun consultar(docEntry: Int): SaldoPixPedido = ler(docEntry).saldo

    fun exigirDisponivel(docEntry: Int, pedido: PixRequestAdiantamento) {
        val atual = ler(docEntry)
        if (atual.cliente != pedido.cardCode || atual.filial != pedido.idFilial) {
            throw PedidoRecusadoException("O cliente ou a filial informados não correspondem ao pedido.")
        }
        atual.saldo.motivo?.let { throw PedidoRecusadoException(it) }
        val disponivel = atual.saldo.valorDisponivel
        if (pedido.valor.signum() <= 0 || pedido.valor.stripTrailingZeros().scale() > 2 || pedido.valor > disponivel) {
            throw PedidoRecusadoException("Informe um valor maior que zero, com até duas casas decimais, dentro do saldo disponível de ${reais(disponivel)} para este pedido.")
        }
    }

    private fun reais(valor: BigDecimal) = NumberFormat.getCurrencyInstance(Locale.forLanguageTag("pt-BR")).format(valor)

    private fun ler(docEntry: Int): Estado {
        val linha = odbc.consultar(SqlResource.carregar("odbc/pix-saldo-pedido.sql"), mapOf("pedido" to docEntry), 1)
            .rows.singleOrNull() ?: throw PedidoRecusadoException("Pedido de venda não encontrado.")
        fun decimal(coluna: String): BigDecimal = checkNotNull(linha[coluna]).toString().toBigDecimal()
        val emAberto = decimal("ValorEmAberto").max(BigDecimal.ZERO).setScale(2, RoundingMode.DOWN)
        val contrato = decimal("Contrato").intValueExact().takeIf { it > 0 }
        val vendaFutura = contrato != null || decimal("EntregaVF").signum() != 0
        // a entrega do contrato já está paga pelo adiantamento dele: cobrar o pedido seria cobrar de novo
        val disponivel = if (vendaFutura) BigDecimal.ZERO.setScale(2)
            else (emAberto - decimal("ValorComprometido")).max(BigDecimal.ZERO).setScale(2, RoundingMode.DOWN)
        val pago = decimal("ValorPago").setScale(2, RoundingMode.HALF_UP)
        val motivo = when {
            disponivel.signum() > 0 -> null
            vendaFutura -> "Este pedido é uma entrega ${contrato?.let { "do contrato de venda futura $it" } ?: "de um contrato de venda futura"} " +
                "e não pode ter PIX próprio. Gere o PIX pela tela do contrato."
            emAberto.signum() == 0 -> "Este pedido não tem mais valor a faturar: já foi todo faturado, encerrado ou cancelado."
            pago >= emAberto -> "Este pedido já está todo pago: há ${reais(pago)} em adiantamentos pagos e ainda não usados em nota, " +
                "para ${reais(emAberto)} em aberto."
            else -> "O valor em aberto deste pedido já está coberto por um adiantamento que aguarda pagamento. " +
                "Para gerar outro PIX, solicite ao financeiro o cancelamento desse adiantamento."
        }
        return Estado(
            SaldoPixPedido(decimal("ValorTotal").setScale(2, RoundingMode.HALF_UP),
                pago, emAberto, disponivel, motivo),
            checkNotNull(linha["CardCode"]).toString(),
            decimal("BPLId").intValueExact(),
        )
    }

    private data class Estado(val saldo: SaldoPixPedido, val cliente: String, val filial: Int)
}
