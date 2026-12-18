package br.andrew.sap.model.sap.documents.base.adiantamento

import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * diferenca: quanto da nota ficou sem adiantamento (0 = coberta).
 * sobra: saldo de adiantamento que foi sacado ALEM do total da nota (centavos absorvidos); o
 * excedente vira ganho de spread na conciliacao. 0 quando nada foi absorvido.
 */
class ApropriacaoResultado(
    val downPayments: List<DownPaymentsToDraw>,
    val diferenca: BigDecimal,
    val sobra: BigDecimal = BigDecimal.ZERO
)

/**
 * toleranciaSobra: se, depois de cobrir a nota, o saldo que resta nos adiantamentos for de no
 * maximo esse valor, saca tudo (a sobra de centavos nao fica parada no adiantamento sem tela que a
 * mostre). Zero (padrao) mantem o comportamento antigo: saca exatamente o total da nota. Quem chama
 * so passa tolerancia quando nenhuma outra entrega do contrato pode usar esse saldo.
 */
class ApropriacaoAdiantamento(
    val invoice : Invoice,
    val adiantamentos : List<DownPayment>,
    val toleranciaSobra : BigDecimal = BigDecimal.ZERO,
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
        if(totalNecessario.signum() == 0 && toleranciaSobra.signum() > 0)
            return absorverSobra(disponiveis, resultado)
        return ApropriacaoResultado(resultado.toList(), totalNecessario)
    }

    private fun absorverSobra(disponiveis: List<DownPayment>, sacados: List<DownPaymentsToDraw>): ApropriacaoResultado {
        val restante = disponiveis.associate { adiantamento ->
            val sacado = sacados.filter { it.docEntry == adiantamento.docEntry }
                .fold(BigDecimal.ZERO) { acc, it -> acc + (it.grossAmountToDraw ?: BigDecimal.ZERO) }
            adiantamento.docEntry to adiantamento.adiantamentoDisponivel().subtract(sacado)
        }.filterValues { it.signum() > 0 }
        val sobra = restante.values.fold(BigDecimal.ZERO, BigDecimal::add)
        // centavos de verdade: fracao abaixo do centavo nao vira lancamento contabil
        val emCentavos = sobra.setScale(2, RoundingMode.HALF_UP).compareTo(sobra) == 0
        if(sobra.signum() == 0 || sobra > toleranciaSobra || !emCentavos)
            return ApropriacaoResultado(sacados.toList(), BigDecimal.ZERO)
        val ajustados = sacados.map { draw ->
            DownPaymentsToDraw().also {
                it.docEntry = draw.docEntry
                it.grossAmountToDraw = (draw.grossAmountToDraw ?: BigDecimal.ZERO) + (restante[draw.docEntry] ?: BigDecimal.ZERO)
            }
        }
        val novos = restante.filterKeys { docEntry -> sacados.none { it.docEntry == docEntry } }
            .map { (docEntry, valor) -> DownPaymentsToDraw().also { it.docEntry = docEntry; it.grossAmountToDraw = valor } }
        return ApropriacaoResultado(ajustados + novos, BigDecimal.ZERO, sobra)
    }

    fun get() : List<DownPaymentsToDraw>{
        val resultado = calcular()
        return if(resultado.diferenca.compareTo(BigDecimal.ZERO) == 0)
            resultado.downPayments
        else
            listOf()
    }
}
