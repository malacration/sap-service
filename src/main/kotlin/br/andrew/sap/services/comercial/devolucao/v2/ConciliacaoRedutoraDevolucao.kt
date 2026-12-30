package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.services.comercial.emReaisComNatureza
import br.andrew.sap.services.comercial.emReais
import br.andrew.sap.model.sap.comercial.ReconciliationRow
import java.math.BigDecimal
import java.math.RoundingMode

/** Linha de odbc/devolucao-entrega-partidas-redutora.sql: saldo em aberto na conta redutora do cliente. */
data class PartidaRedutora(
    val origem: String,
    val transId: Int,
    val linha: Int,
    val shortName: String?,
    val debito: BigDecimal,
    val credito: BigDecimal,
    val documento: Int? = null,
    val operacao: String? = null,
) {
    fun valor(): ReconciliationRow = object : ReconciliationRow {
        override fun transNumReconciliation() = transId
        override fun transRowId() = linha
        override fun reconcileAmount() = (if (debito.signum() != 0) debito else credito).toDouble()
        override fun shortNameReconciliation() = shortName
    }

    companion object {
        fun de(row: Map<String, Any?>) = PartidaRedutora(
            row["Origem"].toString(),
            row["TransId"].toString().toBigDecimal().intValueExact(),
            row["Linha"].toString().toBigDecimal().intValueExact(),
            row["ShortName"]?.toString(),
            row["Debito"]?.toString()?.toBigDecimal() ?: BigDecimal.ZERO,
            row["Credito"]?.toString()?.toBigDecimal() ?: BigDecimal.ZERO,
            row["Documento"]?.toString()?.toBigDecimal()?.intValueExact(),
            row["Operacao"]?.toString(),
        )
    }
}

/** O que fazer com o lado da redutora depois da devolucao (passo k). */
sealed interface AcaoRedutora {
    /** Nada em aberto: ja fechado (nova tentativa) ou nunca houve. */
    data object Nada : AcaoRedutora

    /**
     * Debito e credito em aberto se anulam: concilia todos. [comApropriacao] = um dos creditos e a
     * apropriacao ativa (reapropriacao do saldo) e o VFET tem de virar VFEC junto.
     */
    data class Fechar(val debitos: List<PartidaRedutora>, val creditos: List<PartidaRedutora>, val comApropriacao: Boolean) : AcaoRedutora

    /** Sobra exatamente o saldo da nota (total - devolucoes) no debito do VFET: reapropriar esse valor. */
    data class Reapropriar(val valor: BigDecimal, val debitos: List<PartidaRedutora>, val creditos: List<PartidaRedutora>) : AcaoRedutora

    /** O saldo da nota e so centavos de arredondamento das devolucoes: vai para a conta de perda, nao para o adiantamento. */
    data class Absorver(val valor: BigDecimal) : AcaoRedutora
}

/**
 * Lado da conta redutora (venda-futura.conta-controle) da devolucao de uma entrega de venda futura.
 *
 * Depois do cancelamento da conciliacao da apropriacao (R-RED) e da devolucao, ficam em aberto: o debito
 * do VFET (total da nota), os creditos dos VFDV (total de cada devolucao), e os extras com seus estornos
 * de hoje, que se anulam aos pares. O liquido (debitos - creditos) tem de ser o saldo que fica na nota
 * (total da nota - devolucoes, lidos do SAP depois da ORIN) ao centavo; qualquer outra coisa para.
 */
object ConciliacaoRedutoraDevolucao {
    private val DEBITO = setOf("VFET", "SOBRA")
    private val CREDITO = setOf("VFDV", "APROPRIACAO", "SPREAD")

    fun montar(partidas: List<PartidaRedutora>, saldoNota: BigDecimal): AcaoRedutora {
        val inesperadas = partidas.filter {
            when (it.origem) {
                in DEBITO -> it.credito.signum() != 0 || it.debito.signum() < 0
                in CREDITO -> it.debito.signum() != 0 || it.credito.signum() < 0
                "ESTORNO" -> (it.debito.signum() != 0) == (it.credito.signum() != 0)
                else -> true
            }
        }
        if (inesperadas.isNotEmpty())
            throw IllegalStateException("Partida em aberto no lado inesperado da conta redutora " +
                "(${inesperadas.joinToString { "${it.origem} ${it.transId}/${it.linha}" }}); confira no SAP")
        if (partidas.isEmpty()) return AcaoRedutora.Nada
        if (partidas.count { it.origem == "VFET" } > 1)
            throw IllegalStateException("Mais de uma linha da reclassificação em aberto na conta redutora; confira no SAP")
        if (partidas.count { it.origem == "APROPRIACAO" } > 1)
            throw IllegalStateException("Mais de uma apropriação da nota com saldo em aberto; confira no SAP")

        val debitos = partidas.filter { it.debito.signum() > 0 }
        val creditos = partidas.filter { it.credito.signum() > 0 }
        val totalDebito = debitos.fold(BigDecimal.ZERO) { s, it -> s + it.debito }
        val totalCredito = creditos.fold(BigDecimal.ZERO) { s, it -> s + it.credito }
        val liquido = (totalDebito - totalCredito).setScale(2, RoundingMode.HALF_UP)
        val saldo = saldoNota.setScale(2, RoundingMode.HALF_UP)
        val comApropriacao = creditos.any { it.origem == "APROPRIACAO" }

        if (liquido.signum() == 0)
            return AcaoRedutora.Fechar(debitos, creditos, comApropriacao)
        if (!comApropriacao && saldo.signum() > 0 && liquido.compareTo(saldo) == 0 && debitos.any { it.origem == "VFET" })
            return if (CentavosDevolucao.residuo(saldo)) AcaoRedutora.Absorver(saldo) else AcaoRedutora.Reapropriar(saldo, debitos, creditos)
        throw IllegalStateException("A conta redutora da nota tem ${liquido.emReaisComNatureza()} em aberto e o saldo da nota é ${saldo.emReais()}; " +
            "a conciliação precisa de análise manual")
    }
}
