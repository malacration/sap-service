package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.security.liberacao.Liberacao
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Vencimento do boleto que a troca emite (complementar ou residual). Boleto ja vencido nunca e renovado
 * sozinho (o antigo Document.calcularDataDeVencimento renovava): tirava o bloqueio de inadimplencia do contrato.
 *
 *  - liberacao INADIMPLENCIA_CONTRATO com novo vencimento: vale sempre, como foi digitado (decisao do usuario de 2026-12-29), e
 *    guarda o original quando ele ja venceu;
 *  - vencimento original de hoje em diante: mantem o original, com o minimo de [comPrazoMinimo];
 *  - vencimento original no passado: exige a liberacao INADIMPLENCIA_CONTRATO com novo vencimento.
 */
data class VencimentoTroca(
    val data: LocalDate?,
    /** Preenchido quando o original ja tinha vencido: vai para U_vencimento_original do boleto novo. */
    val original: LocalDate?,
    val exigeLiberacao: Boolean,
    val erro: String? = null,
    val aviso: String? = null,
) {
    companion object {
        private val BR = DateTimeFormatter.ofPattern("dd/MM/yyyy")

        /** Prazo para o cliente receber e pagar o boleto novo da troca (decisao do usuario de 2026-12-29). */
        private const val DIAS_MINIMOS = 5L

        /** Data calculada pelo sistema para boleto da troca. A digitada numa liberacao nao passa por aqui. */
        fun comPrazoMinimo(data: LocalDate, hoje: LocalDate): LocalDate = maxOf(data, hoje.plusDays(DIAS_MINIMOS))

        /** Novo vencimento que o liberador digitou; nulo = liberacao sem data, ou sem liberacao. */
        fun digitado(liberacao: Liberacao?): LocalDate? = liberacao?.vencimento?.let { LocalDate.parse(it.take(10)) }

        fun br(data: LocalDate): String = data.format(BR)

        fun decidir(original: LocalDate, hoje: LocalDate, liberacao: Liberacao?): VencimentoTroca {
            val novo = digitado(liberacao)
            val vencido = original.isBefore(hoje)
            // Em dia, o original nao vai para o boleto novo: a inadimplencia passaria a contar por ele, e nao pela data liberada.
            if (novo != null)
                return VencimentoTroca(novo, original.takeIf { vencido }, exigeLiberacao = true, aviso = if (vencido) null else
                    "O novo adiantamento vence em ${br(novo)}, a data digitada na liberação de inadimplência, e não em ${br(original)}, " +
                        "o vencimento do adiantamento que a troca devolve.")
            if (!vencido)
                return VencimentoTroca(comPrazoMinimo(original, hoje), null, exigeLiberacao = false)
            return if (liberacao != null)
                VencimentoTroca(null, original, true, erro =
                    "O adiantamento que a troca substitui venceu em ${br(original)}: a liberação de inadimplência " +
                        "precisa informar o novo vencimento. Peça ao liberador um código com o novo vencimento.")
            else
                VencimentoTroca(null, original, true, aviso =
                    "O adiantamento que a troca substitui venceu em ${br(original)}: a troca precisa de liberação " +
                        "de inadimplência com o novo vencimento.")
        }
    }
}
