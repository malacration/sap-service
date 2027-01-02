package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.Status
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigDecimal
import java.math.RoundingMode

enum class SituacaoResumo { BALANCEADO, FALTAM, SOBRAM, CANCELADO }

/**
 * Os valores do cabecalho do contrato aberto. Saem da mesma consulta da lista ([ContratosListaService.resumo]) e ja prontos: a tela nao
 * soma nem compara. No contrato cancelado, o que falta entregar e as comparacoes sao nulos.
 */
data class ResumoContrato(
    val contrato: Int,
    val situacao: SituacaoResumo,
    /** Produtos pelo preco negociado mais [frete]. */
    val total: BigDecimal,
    val frete: BigDecimal,
    /** Notas de entrega menos devolucoes, com o frete delas. */
    val entregue: BigDecimal,
    /** So os produtos, como na coluna da lista. O frete que ainda vai nas notas esta em [freteAEntregar]. */
    @get:JsonProperty("aEntregar")
    val aEntregar: BigDecimal?,
    val freteAEntregar: BigDecimal?,
    val adiantamentos: BigDecimal,
    /** Quanto de [adiantamentos] ja foi pago. */
    val recebido: BigDecimal,
    /** Quanto falta ou sobra em adiantamentos, sempre positivo; [situacao] diz qual dos dois. Zero = dentro da folga. */
    val diferenca: BigDecimal?,
    /** Entregue acima do que os adiantamentos cobrem; zero = coberto. */
    val entregueSemCobertura: BigDecimal?,
    /**
     * [total] - ([entregue] + [aEntregar] + [freteAEntregar]): as notas sairam por valor diferente do negociado (ou com o adiantamento
     * abatido nelas). Positivo = as notas somam menos. Nao e desbalanceamento; vai para a tela explicar por que a conta nao fecha.
     */
    val diferencaDasNotas: BigDecimal?,
) {
    companion object {
        /** A folga do "Desbalanceado" da lista (contratos-lista.sql), que decide a [situacao]; aqui vale para as outras duas comparacoes. */
        private val FOLGA = BigDecimal("0.10")

        /** [desbalanceado] e [diferenca] (total - adiantamentos) vem da consulta: a regra e a da lista, e nao outra conta daqui. */
        fun de(contrato: Int, status: String, total: BigDecimal, frete: BigDecimal, entregue: BigDecimal, aEntregar: BigDecimal?,
               freteAEntregar: BigDecimal?, adiantamentos: BigDecimal, recebido: BigDecimal, diferenca: BigDecimal, desbalanceado: Boolean): ResumoContrato {
            fun BigDecimal.reais() = setScale(2, RoundingMode.HALF_UP)
            fun BigDecimal.foraDaFolga() = if (abs() > FOLGA) reais() else BigDecimal.ZERO.reais()
            val cancelado = status == Status.cancelado.name
            return ResumoContrato(contrato,
                situacao = when {
                    cancelado -> SituacaoResumo.CANCELADO
                    !desbalanceado -> SituacaoResumo.BALANCEADO
                    diferenca.signum() > 0 -> SituacaoResumo.FALTAM
                    else -> SituacaoResumo.SOBRAM
                },
                total.reais(), frete.reais(), entregue.reais(), aEntregar?.reais(), freteAEntregar?.reais(), adiantamentos.reais(), recebido.reais(),
                diferenca = if (cancelado) null else if (desbalanceado) diferenca.abs().reais() else BigDecimal.ZERO.reais(),
                entregueSemCobertura = if (cancelado) null else (entregue - adiantamentos).max(BigDecimal.ZERO).foraDaFolga(),
                diferencaDasNotas = if (cancelado) null else
                    (total - entregue - (aEntregar ?: BigDecimal.ZERO) - (freteAEntregar ?: BigDecimal.ZERO)).foraDaFolga())
        }
    }
}
