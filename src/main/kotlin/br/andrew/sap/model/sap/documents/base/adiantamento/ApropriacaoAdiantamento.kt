package br.andrew.sap.model.sap.documents.base.adiantamento

import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import java.math.BigDecimal

/** diferenca: quanto da nota ficou sem adiantamento (0 = coberta). */
class ApropriacaoResultado(
    val downPayments: List<DownPaymentsToDraw>,
    val diferenca: BigDecimal
)

/**
 * Saca dos adiantamentos exatamente o valor da nota. O que sobra, mesmo centavos, e do cliente e fica no
 * adiantamento: nunca vira ganho da empresa (decisao do usuario de 2026-12-22).
 */
class ApropriacaoAdiantamento(
    val invoice : Invoice,
    val adiantamentos : List<DownPayment>,
    /**
     * Quanto apropriar; padrao o total da nota. A devolucao pelo portal reapropria so o saldo que fica
     * na nota (total - devolucoes).
     */
    val valorNecessario : BigDecimal = BigDecimal(invoice.DocTotal ?: "0"),
){

    fun calcular() : ApropriacaoResultado {
        var totalNecessario = valorNecessario
        var resultado = mutableListOf<DownPaymentsToDraw>()
        val disponiveis = adiantamentos.filter { it.adiantamentoDisponivel().compareTo(BigDecimal.ZERO) > 0}
        disponiveis.forEach { adiantamento ->
                if(totalNecessario.compareTo(BigDecimal.ZERO) == 0)
                    return@forEach
                if(adiantamento.adiantamentoDisponivel().compareTo(totalNecessario) >= 0) {
                    resultado.add(DownPaymentsToDraw().also {
                        it.docEntry = adiantamento.docEntry
                        it.grossAmountToDraw = totalNecessario
                    })
                    totalNecessario = BigDecimal.ZERO
                } else {
                    resultado.add(DownPaymentsToDraw().also {
                        it.docEntry = adiantamento.docEntry
                        it.grossAmountToDraw = adiantamento.adiantamentoDisponivel()
                    })
                    totalNecessario = totalNecessario.minus(adiantamento.adiantamentoDisponivel())
                }
        }
        // O loop acima nunca puxa mais do que totalNecessario, então o residual nunca fica negativo.
        require(totalNecessario.signum() >= 0) { "Resíduo da apropriação não pode ser negativo" }
        return ApropriacaoResultado(resultado.toList(), totalNecessario)
    }

    fun get() : List<DownPaymentsToDraw>{
        val resultado = calcular()
        return if(resultado.diferenca.compareTo(BigDecimal.ZERO) == 0)
            resultado.downPayments
        else
            listOf()
    }
}
