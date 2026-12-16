package br.andrew.sap.services.comercial.troca

import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Document
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Saldo de frete do contrato: o que falta cobrar e sobre quantas unidades.
 *
 *     freteResidual      = U_valorFrete - frete ja faturado (notas de entrega - devolucoes)
 *     quantidadeResidual = quantidade do contrato - quantidade ja faturada
 *
 * E a mesma base do rateio de cada retirada (PedidoRetirada.freteResidual) e da revalidacao na
 * SBO_SP_VALIDACAO_VENDA_FUTURA. A troca usa o mesmo numero para abater o frete da quantidade
 * removida, entao remocao e retiradas seguintes continuam fechando no valor do contrato.
 */
data class SaldoFreteContrato(
    val freteResidual: BigDecimal,
    val quantidadeResidual: BigDecimal,
    val freteFaturado: BigDecimal,
    val quantidadeFaturada: BigDecimal,
) {
    val positivo: Boolean get() = freteResidual.signum() > 0 && quantidadeResidual.signum() > 0

    /** Frete por unidade do saldo, so para exibir. Nulo quando nao ha saldo. */
    fun porUnidade(): BigDecimal? =
        if (positivo) freteResidual.divide(quantidadeResidual, 4, RoundingMode.HALF_UP) else null

    /**
     * Frete residual de `quantidade` unidades. Multiplica antes de dividir e arredonda uma vez, na
     * mesma ordem da SBO_SP_VALIDACAO_VENDA_FUTURA. Nulo quando nao ha saldo a ratear.
     */
    fun freteDe(quantidade: BigDecimal): BigDecimal? =
        if (positivo) freteResidual.multiply(quantidade).divide(quantidadeResidual, 2, RoundingMode.HALF_DOWN) else null
}

object FreteResidualContrato {

    /**
     * Devolucao que estorna adiantamento (linha com base 203) fica de fora: a linha tem quantidade =
     * valor e preco 1, e inflaria a base residual (contrato 699). O filtro e por documento, igual a
     * SBO_SP_VALIDACAO_VENDA_FUTURA (NOT EXISTS em RIN1 BaseType = 203).
     */
    fun entregasValidas(entregasFaturadas: List<Document>): List<Document> =
        entregasFaturadas.filter { doc -> doc.DocumentLines.none { it.BaseType == DocumentTypes.oDownPayments.value } }

    fun saldo(valorFrete: Double, quantidadeTotal: Double, entregasFaturadas: List<Document>): SaldoFreteContrato {
        val entregas = entregasValidas(entregasFaturadas)
        val freteFaturado = entregas.fold(BigDecimal.ZERO) { acc, doc ->
            acc.plus(doc.freteDespesaAdicional().multiply(BigDecimal(doc.sinalNoContrato())))
        }
        val quantidadeFaturada = entregas.fold(BigDecimal.ZERO) { acc, doc ->
            acc.plus(doc.quantidadeProdutos().multiply(BigDecimal(doc.sinalNoContrato())))
        }
        return SaldoFreteContrato(
            BigDecimal(valorFrete.toString()).minus(freteFaturado),
            BigDecimal(quantidadeTotal.toString()).minus(quantidadeFaturada),
            freteFaturado,
            quantidadeFaturada,
        )
    }

    /** Quantidade liquida ja entregue por item (notas de entrega menos devolucoes). */
    fun entreguePorItem(entregasFaturadas: List<Document>): Map<String, BigDecimal> =
        entregasValidas(entregasFaturadas)
            .flatMap { doc ->
                doc.DocumentLines.mapNotNull { linha ->
                    val item = linha.ItemCode ?: return@mapNotNull null
                    val qtd = BigDecimal(linha.Quantity.replace(',', '.').ifBlank { "0" })
                    item to qtd.multiply(BigDecimal(doc.sinalNoContrato()))
                }
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, qs) -> qs.fold(BigDecimal.ZERO, BigDecimal::add) }
}
