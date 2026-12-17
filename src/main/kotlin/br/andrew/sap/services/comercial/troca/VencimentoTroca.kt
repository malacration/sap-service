package br.andrew.sap.services.comercial.troca

import br.andrew.sap.model.self.vendafutura.CampoNovoVendaFutura
import br.andrew.sap.model.self.vendafutura.CamposNovosVendaFutura
import br.andrew.sap.services.security.liberacao.Liberacao
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Vencimento do boleto que a troca emite (complementar ou residual). Nunca renova para hoje + 5
 * (o antigo Document.calcularDataDeVencimento): boleto vencido continuaria vencido, e renovar
 * tirava o bloqueio de inadimplencia do contrato.
 *
 *  - liberacao INADIMPLENCIA_CONTRATO com novo vencimento: usa o novo e guarda o original;
 *  - vencimento original de hoje em diante: mantem o original;
 *  - vencimento original no passado: exige a liberacao INADIMPLENCIA_CONTRATO com novo vencimento.
 *
 * Renegociar boleto vencido so com U_vencimento_original confirmado no SAP (CamposNovosVendaFutura): sem ele o
 * boleto novo sairia sem o vencimento original e a divida deixaria de contar como atrasada (a inadimplencia da
 * retirada le esse campo). Ate la a troca recusa, em vez de perder o historico.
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

        fun decidir(original: LocalDate, hoje: LocalDate, liberacao: Liberacao?): VencimentoTroca {
            val novo = liberacao?.vencimento?.let { LocalDate.parse(it.take(10)) }
            val vencido = original.isBefore(hoje)
            if (novo != null && vencido && !CamposNovosVendaFutura.ativo(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL))
                return VencimentoTroca(null, original, true, erro =
                    "O adiantamento que a troca substitui venceu em ${original.format(BR)} e o SAP ainda nao tem o campo " +
                        "U_vencimento_original confirmado: o boleto novo perderia o vencimento original. A troca fica " +
                        "bloqueada ate o campo existir no SAP; acione o suporte.")
            if (novo != null)
                return VencimentoTroca(novo, if (vencido) original else null, exigeLiberacao = vencido)
            if (!vencido)
                return VencimentoTroca(original, null, exigeLiberacao = false)
            return if (liberacao != null)
                VencimentoTroca(null, original, true, erro =
                    "O adiantamento que a troca substitui venceu em ${original.format(BR)}: a liberacao de inadimplencia " +
                        "precisa informar o novo vencimento. Peca ao liberador um codigo com o novo vencimento.")
            else
                VencimentoTroca(null, original, true, aviso =
                    "O adiantamento que a troca substitui venceu em ${original.format(BR)}: a troca precisa de liberacao " +
                        "de inadimplencia com o novo vencimento.")
        }
    }
}
