package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.comercial.emReais
import br.andrew.sap.model.self.vendafutura.TipoFrete
import java.math.BigDecimal
import java.math.RoundingMode

/** Frete por unidade da tabela vigente para uma quantidade de referencia (FreteContratoService.freteUnitario). */
data class FreteTabela(
    val regiao: String?,
    val localidade: Int,
    val distanciaKm: Double,
    val faixaQuantidade: Int?,
    val valorKm: Double?,
    val custoTransporte: Double,
    val quantidadeReferencia: Double,
    val minimoEntrega: Int?,
    /** Nulo = quantidade de referencia abaixo do minimo de entrega da regiao. */
    val porUnidade: BigDecimal?,
    /** So exibicao (U_NomeRegiao, senao Name). */
    val regiaoNome: String? = null,
) {
    val abaixoDoMinimo: Boolean get() = porUnidade == null
}

/**
 * Onde o frete foi calculado, para a tela da troca. Com quantidade adicionada pela tabela: a regiao e
 * a localidade da propria consulta. Sem consulta (remocao, quantidade liquida zero, frete digitado):
 * a regiao vigente da filial e a localidade gravada no contrato, so como referencia. Nomes podem
 * vir nulos (cadastro faltando).
 */
data class LocalFrete(
    val regiao: String?,
    val regiaoNome: String?,
    val localidade: Int?,
    val localidadeNome: String?,
    /** A tabela de frete foi consultada com esta regiao e localidade. */
    val usadoNaTabela: Boolean = false,
)

enum class BaseFrete {
    /** Frete residual por unidade do contrato: (frete - faturado) / (quantidade - faturada). */
    RESIDUAL,
    /** Tabela vigente da regiao, faixa pela quantidade do contrato depois da troca. */
    TABELA,
    /** Valor por unidade digitado e liberado por OTP (FRETE_TROCA). */
    MANUAL,
    /** Contrato abaixo do minimo de entrega depois da troca: mantido o frete por unidade do contrato. */
    CONTRATO_ABAIXO_MINIMO,
}

data class ParteFrete(
    val quantidade: BigDecimal,
    val porUnidade: BigDecimal,
    val total: BigDecimal,
    val base: BaseFrete,
    val tabela: FreteTabela? = null,
)

data class EntradaFreteTroca(
    val tipo: TipoFrete,
    val freteAtual: BigDecimal,
    val quantidadeAtual: BigDecimal,
    val quantidadeAdicionada: BigDecimal,
    val quantidadeRemovida: BigDecimal,
    val saldo: SaldoFreteContrato,
    val freteManualPorUnidade: BigDecimal? = null,
    /** Frete da tabela para a quantidade de referencia. Pode lancar (cadastro faltando). */
    val tabela: (quantidadeReferencia: Double) -> FreteTabela,
)

data class ResultadoFreteTroca(
    val freteNovo: BigDecimal,
    val removido: ParteFrete? = null,
    val adicionado: ParteFrete? = null,
    val erros: List<String> = emptyList(),
    val avisos: List<String> = emptyList(),
    /** A troca usa frete digitado: exige a liberacao FRETE_TROCA. */
    val exigeLiberacaoFrete: Boolean = false,
)

/**
 * Regra do frete na troca de venda futura:
 *
 *  - so a quantidade LIQUIDA muda o frete: trocar produto pela mesma quantidade nao paga frete novo;
 *  - quantidade liquida removida abate pelo frete residual por unidade do contrato, nunca consulta
 *    a tabela e nunca aumenta o frete;
 *  - quantidade liquida adicionada paga pela tabela vigente (faixa e minimo pela quantidade do
 *    contrato depois da troca) ou pelo valor digitado com liberacao FRETE_TROCA (sem piso);
 *  - retirada nao tem frete; entrega com frete zero e contrato sem tipo sao recusados.
 *
 * A troca nunca recalcula o frete do contrato inteiro.
 */
object FreteTroca {

    fun calcular(e: EntradaFreteTroca): ResultadoFreteTroca {
        val erros = mutableListOf<String>()
        val avisos = mutableListOf<String>()
        val liquida = e.quantidadeAdicionada.subtract(e.quantidadeRemovida)
        val manual = e.freteManualPorUnidade

        when (e.tipo) {
            TipoFrete.INDEFINIDO -> erros += "Não foi possível identificar se o contrato é de entrega ou retirada " +
                "(o pedido de origem está sem Incoterms). Classifique o contrato antes da troca."
            TipoFrete.RETIRADA -> {
                if (e.freteAtual.signum() != 0)
                    erros += "Contrato de retirada com valor de frete (${e.freteAtual.emReais()}). " +
                        "Corrija o frete do contrato antes da troca."
                if (manual != null)
                    erros += "Contrato de retirada não tem frete: não informe frete na troca."
            }
            TipoFrete.ENTREGA -> {
                if (e.freteAtual.signum() <= 0)
                    erros += "Contrato de entrega sem valor de frete: corrija o frete do contrato antes da troca."
            }
        }
        if (manual != null && manual.signum() < 0)
            erros += "O frete digitado não pode ser negativo."
        if (manual != null && liquida.signum() <= 0 && e.tipo == TipoFrete.ENTREGA)
            erros += "Frete digitado só vale quando a troca adiciona quantidade ao contrato."

        if (erros.isNotEmpty() || e.tipo != TipoFrete.ENTREGA)
            return ResultadoFreteTroca(e.freteAtual, erros = erros, avisos = avisos)

        return when (liquida.signum()) {
            0 -> ResultadoFreteTroca(e.freteAtual, avisos = avisos)
            -1 -> remover(e, liquida.negate(), avisos)
            else -> adicionar(e, liquida, avisos)
        }
    }

    private fun remover(e: EntradaFreteTroca, quantidade: BigDecimal, avisos: MutableList<String>): ResultadoFreteTroca {
        val abatido = e.saldo.freteDe(quantidade)
        if (abatido == null) {
            avisos += "O contrato não tem saldo de frete a abater; o frete fica como está."
            return ResultadoFreteTroca(e.freteAtual, ParteFrete(quantidade, BigDecimal.ZERO.setScale(4), BigDecimal.ZERO.setScale(2), BaseFrete.RESIDUAL), avisos = avisos)
        }
        // nunca abaixo de zero nem acima do frete atual
        val total = abatido.min(e.freteAtual).max(BigDecimal.ZERO)
        val parte = ParteFrete(quantidade, e.saldo.porUnidade() ?: BigDecimal.ZERO, total, BaseFrete.RESIDUAL)
        return ResultadoFreteTroca(e.freteAtual.subtract(total), removido = parte, avisos = avisos)
    }

    private fun adicionar(e: EntradaFreteTroca, quantidade: BigDecimal, avisos: MutableList<String>): ResultadoFreteTroca {
        val manual = e.freteManualPorUnidade
        if (manual != null) {
            val total = manual.multiply(quantidade).setScale(2, RoundingMode.HALF_UP)
            return ResultadoFreteTroca(e.freteAtual.add(total),
                adicionado = ParteFrete(quantidade, manual, total, BaseFrete.MANUAL),
                avisos = avisos, exigeLiberacaoFrete = true)
        }
        val referencia = e.quantidadeAtual.add(quantidade)
        val tabela = try {
            e.tabela(referencia.toDouble())
        } catch (ex: Exception) {
            return ResultadoFreteTroca(e.freteAtual, erros = listOf(
                "Não foi possível calcular o frete da quantidade adicionada: ${ex.message}. " +
                    "Corrija o cadastro de frete ou informe o frete com código de liberação."), avisos = avisos)
        }
        val (porUnidade, base) = if (tabela.porUnidade != null) {
            tabela.porUnidade to BaseFrete.TABELA
        } else {
            avisos += "Depois da troca o contrato fica abaixo do mínimo de entrega da região " +
                "(${tabela.minimoEntrega} unidades). Mantido o frete por unidade do contrato."
            val contrato = e.saldo.porUnidade()
                ?: if (e.quantidadeAtual.signum() > 0) e.freteAtual.divide(e.quantidadeAtual, 4, RoundingMode.HALF_UP) else BigDecimal.ZERO
            contrato to BaseFrete.CONTRATO_ABAIXO_MINIMO
        }
        val total = porUnidade.multiply(quantidade).setScale(2, RoundingMode.HALF_UP)
        return ResultadoFreteTroca(e.freteAtual.add(total),
            adicionado = ParteFrete(quantidade, porUnidade, total, base, tabela), avisos = avisos)
    }
}
