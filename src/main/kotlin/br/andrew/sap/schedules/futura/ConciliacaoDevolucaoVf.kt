package br.andrew.sap.schedules.futura

import br.andrew.sap.model.sap.comercial.InternalReconciliations
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.model.sap.documents.base.InstallmentRow
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal

/** Linha de lancamento em aberto de uma entrega devolvida (NF, VFET ou VFDV). Ver devolucao-vf-lancamentos-abertos.sql. */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
data class LancamentoAbertoVf(
    val Origem: String = "",
    val TransId: Int = 0,
    val LineId: Int = 0,
    val ShortName: String = "",
    val Account: String = "",
    val BalDueDeb: BigDecimal = BigDecimal.ZERO,
    val BalDueCred: BigDecimal = BigDecimal.ZERO,
)

/**
 * Monta as reconciliacoes que fecham o que sobrou da NF devolvida: ramo cliente (NF + VFDV contra
 * VFET) e ramo conta-controle (VFET contra VFDV). Funcao pura: nao acessa SAP.
 */
object ConciliacaoDevolucaoVf {
    private val ZERO = BigDecimal.ZERO.setScale(2)

    private val ORIGENS = setOf("NF", "VFET", "VFDV")

    fun montar(todas: List<LancamentoAbertoVf>, contaControle: String): List<InternalReconciliations> {
        val linhas = todas.filter { it.Origem in ORIGENS }
        val cliente = linhas.filter { it.Account != contaControle }
        val controle = linhas.filter { it.Account == contaControle }
        // Ramo cliente em mais de uma conta nao e conciliavel de uma vez: nao grava nenhum ramo.
        if (cliente.map { it.Account }.distinct().size > 1)
            throw IllegalStateException("Lancamentos abertos do cliente em mais de uma conta: acerto manual")
        return listOfNotNull(
            ramo(
                cliente.deb("VFDV") + cliente.deb("NF"),
                cliente.cred("VFET"),
            ),
            ramo(controle.deb("VFET"), controle.cred("VFDV")),
        )
    }

    private fun vfetsControle(linhas: List<LancamentoAbertoVf>, contaControle: String) =
        linhas.filter { it.Origem == "VFET" && it.Account == contaControle && it.BalDueDeb.signum() > 0 }

    /** Saldo aberto na conta-controle do VFET [transId], por LineId. */
    fun saldoPorLinha(linhas: List<LancamentoAbertoVf>, contaControle: String, transId: Int): Map<Int, BigDecimal> =
        vfetsControle(linhas, contaControle).filter { it.TransId == transId }
            .associate { it.LineId to it.BalDueDeb.setScale(2) }

    fun saldoVfet(linhas: List<LancamentoAbertoVf>, contaControle: String, transId: Int): BigDecimal =
        saldoPorLinha(linhas, contaControle, transId).values.fold(ZERO) { acc, v -> acc + v }.setScale(2)

    fun notaAmbigua(linhas: List<LancamentoAbertoVf>): Boolean = linhas.any { it.Origem == "NF_AMBIGUA" }

    fun devolucaoPendente(linhas: List<LancamentoAbertoVf>): Boolean = linhas.any { it.Origem == "DEV_PENDENTE" }

    /** Motivo para NAO apropriar o VFET [transId] agora (null = pode apropriar). Na duvida, espera. */
    fun bloqueioApropriacao(linhas: List<LancamentoAbertoVf>, contaControle: String, transId: Int): String? = when {
        devolucaoPendente(linhas) -> "devolucao da entrega ainda nao tratada pelo estorno"
        notaAmbigua(linhas) -> "mais de uma NF ativa com o mesmo DocNum, contrato e filial"
        notaAberta(linhas) -> "entrega com devolucao pendente de acerto"
        linhas.any { it.Origem == "VFDV" } -> "VFDV da devolucao ainda com saldo aberto"
        vfetsControle(linhas, contaControle).map { it.TransId }.distinct().size > 1 -> "mais de um VFET aberto na entrega"
        saldoVfet(linhas, contaControle, transId).signum() == 0 -> "VFET sem saldo aberto na conta-controle"
        else -> null
    }

    fun notaAberta(linhas: List<LancamentoAbertoVf>): Boolean =
        linhas.any { it.Origem == "NF" && it.BalDueDeb.signum() > 0 }

    private fun List<LancamentoAbertoVf>.deb(origem: String) =
        filter { it.Origem == origem && it.BalDueDeb.signum() > 0 }.map { it to it.BalDueDeb }

    private fun List<LancamentoAbertoVf>.cred(origem: String) =
        filter { it.Origem == origem && it.BalDueCred.signum() > 0 }.map { it to it.BalDueCred }

    private fun ramo(debitos: List<Pair<LancamentoAbertoVf, BigDecimal>>, creditos: List<Pair<LancamentoAbertoVf, BigDecimal>>): InternalReconciliations? {
        if (debitos.isEmpty() || creditos.isEmpty()) return null
        val valor = debitos.sumOf { it.second }.min(creditos.sumOf { it.second })
        if (valor.signum() <= 0) return null
        return InternalReconciliationsBuilder(distribuir(debitos, valor), distribuir(creditos, valor)).build()
    }

    private fun distribuir(linhas: List<Pair<LancamentoAbertoVf, BigDecimal>>, total: BigDecimal): List<InstallmentRow> {
        var restante = total
        return linhas.mapNotNull { (l, saldo) ->
            val usado = saldo.min(restante)
            restante -= usado
            if (usado.signum() > 0) InstallmentRow(l.TransId, l.LineId, usado.setScale(2).toDouble(), l.ShortName) else null
        }
    }
}
