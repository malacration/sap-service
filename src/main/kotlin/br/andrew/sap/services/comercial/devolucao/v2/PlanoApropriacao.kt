package br.andrew.sap.services.comercial.devolucao.v2

import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest

/** Uma linha de odbc/devolucao-entrega-apropriacao.sql. */
data class LinhaPlanoApropriacao(
    val origem: String,
    val docEntry: Int? = null,
    val docNum: String? = null,
    val data: String? = null,
    val transId: Int? = null,
    val linha: Int? = null,
    val recon: Int? = null,
    val valor: BigDecimal? = null,
    val credito: Boolean? = null,
    val texto: String? = null,
    val papel: String? = null,
    val adiantamento: Int? = null,
) {
    companion object {
        fun de(row: Map<String, Any?>) = LinhaPlanoApropriacao(
            origem = row["Origem"].toString(),
            docEntry = inteiro(row["DocEntry"]),
            docNum = row["DocNum"]?.toString(),
            data = row["Data"]?.toString(),
            transId = inteiro(row["TransId"]),
            linha = inteiro(row["Linha"]),
            recon = inteiro(row["Recon"]),
            valor = row["Valor"]?.toString()?.toBigDecimal(),
            credito = row["Credito"]?.toString()?.let { it == "C" },
            texto = row["Texto"]?.toString(),
            papel = row["Papel"]?.toString(),
            adiantamento = inteiro(row["Adiantamento"]),
        )

        private fun inteiro(v: Any?) = v?.toString()?.toBigDecimal()?.intValueExact()
    }
}

enum class SituacaoApropriacao { NAO_APROPRIADA, APROPRIADA }

data class ApropriacaoPlano(
    val docEntry: Int, val docNum: String?, val data: String?, val transId: Int, val valor: BigDecimal, val operacao: String?,
)

data class SaquePlano(val apropriacao: Int, val adiantamento: Int, val adiantamentoNum: String?, val valor: BigDecimal)

/** Membro da conciliacao da redutora (R-RED) que a devolucao cancela. */
data class MembroRedutora(val transId: Int, val linha: Int, val papel: String, val valor: BigDecimal, val credito: Boolean)

/** Lancamento extra da apropriacao (ganho da sobra ou perda do spread) a estornar com a data de hoje. */
data class ExtraPlano(val tipo: String, val transId: Int, val linha: Int, val valor: BigDecimal, val credito: Boolean)

data class DevolucaoAnterior(val docEntry: Int, val docNum: String?, val valor: BigDecimal, val operacao: String?)

/**
 * O que a devolucao pelo portal vai desfazer na apropriacao da nota (estrategia S1: cancela a apropriacao
 * inteira e reapropria o saldo que fica). Somente leitura; monta a partir de uma consulta so
 * (odbc/devolucao-entrega-apropriacao.sql) e falha fechado: qualquer coisa fora do formato conhecido vira
 * bloqueio e a devolucao fica no processo manual.
 *
 * Formato conhecido de uma entrega apropriada (conferido em HMG, contratos 390/570/627):
 *  - uma apropriacao ativa (OINV com INV9, U_TX_DocEntryRef = nota) e o VFET da nota com TransCode VFEC;
 *  - uma conciliacao manual ativa (R-RED) com a linha da conta controle do VFET (debito) e a linha da
 *    apropriacao (credito), mais, se houver, VFDV de devolucoes da nota (credito), o ganho da sobra
 *    (debito), a perda do spread (credito) e os estornos manuais desses extras de uma devolucao anterior;
 *  - nenhum recredito antigo (AROU "Baixa adiantamento com devolucao" / ODPI de devolucao).
 *
 * Todo cancelamento e lancado com a data de hoje (decisao do usuario 2026-12-18); o periodo de hoje
 * precisa estar aberto (PeriodStat N).
 */
data class PlanoApropriacao(
    val situacao: SituacaoApropriacao,
    val vfet: Int,
    val codigoReclassificacao: String,
    val apropriacao: ApropriacaoPlano?,
    val saques: List<SaquePlano>,
    val reconRedutora: Int?,
    val membros: List<MembroRedutora>,
    val extras: List<ExtraPlano>,
    val devolucoes: List<DevolucaoAnterior>,
    val dataHoje: String?,
    val bloqueios: List<Bloqueio>,
) {
    val apropriada get() = situacao == SituacaoApropriacao.APROPRIADA

    val valorLiberado: BigDecimal get() = saques.fold(BigDecimal.ZERO) { s, it -> s + it.valor }.setScale(2, RoundingMode.HALF_UP)

    val totalDevolvido: BigDecimal get() = devolucoes.fold(BigDecimal.ZERO) { s, it -> s + it.valor }.setScale(2, RoundingMode.HALF_UP)

    /**
     * Estado do SAP que a previa mostrou, sem dinheiro de estimativa: apropriacao, R-RED, cada saque
     * (adiantamento|valor) e os extras. Entra na assinatura da previa; se mudar ate a execucao, 409.
     */
    fun estado(): String = buildString {
        append("ap=").append(apropriacao?.docEntry ?: "-")
        append(";rr=").append(reconRedutora ?: "-")
        append(";vf=").append(vfet).append(':').append(codigoReclassificacao)
        saques.sortedWith(compareBy({ it.apropriacao }, { it.adiantamento })).forEach {
            append(";s=").append(it.adiantamento).append('|').append(it.valor.setScale(2, RoundingMode.HALF_UP).toPlainString())
        }
        extras.sortedBy { it.transId }.forEach { append(";x=").append(it.tipo).append(':').append(it.transId) }
        devolucoes.sortedBy { it.docEntry }.forEach { append(";d=").append(it.docEntry) }
    }

    companion object {
        private val PAPEIS_DEBITO = setOf("VFET", "SOBRA")
        private val PAPEIS_CREDITO = setOf("APROPRIACAO", "VFDV", "SPREAD")

        fun de(linhas: List<LinhaPlanoApropriacao>, vfet: Int, codigoReclassificacao: String): PlanoApropriacao {
            val bloqueios = mutableListOf<Bloqueio>()
            val apropriacoes = linhas.filter { it.origem == "APROPRIACAO" }.map {
                ApropriacaoPlano(it.docEntry!!, it.docNum, it.data, it.transId!!, (it.valor ?: BigDecimal.ZERO).abs(), it.texto)
            }
            val saques = linhas.filter { it.origem == "SAQUE" }.map {
                SaquePlano(it.docEntry!!, it.adiantamento!!, it.docNum, it.valor ?: BigDecimal.ZERO)
            }
            val devolucoes = linhas.filter { it.origem == "DEVOLUCAO" }.map {
                DevolucaoAnterior(it.docEntry!!, it.docNum, it.valor ?: BigDecimal.ZERO, it.texto)
            }
            val recon = linhas.filter { it.origem == "RECON" }
            val estornados = linhas.filter { it.origem == "ESTORNO" }.mapNotNull { it.texto?.trim()?.toIntOrNull() }.toSet()
            val periodo = linhas.firstOrNull { it.origem == "PERIODO" }

            if (apropriacoes.size > 1)
                bloqueios += Bloqueio("APROPRIACAO_MULTIPLA", "A nota tem mais de uma apropriação de adiantamento ativa " +
                    "(${apropriacoes.joinToString { it.docNum ?: it.docEntry.toString() }}); resolva no SAP antes da devolução.")
            val apropriacao = apropriacoes.singleOrNull()
            val vfec = codigoReclassificacao == "VFEC"
            if (vfec && apropriacao == null)
                bloqueios += Bloqueio("APROPRIACAO_INCONSISTENTE", "A reclassificação da nota está conciliada (VFEC) sem apropriação ativa; resolva no SAP.")
            if (!vfec && apropriacoes.isNotEmpty())
                bloqueios += Bloqueio("APROPRIACAO_INCONSISTENTE", "A nota tem apropriação ativa e a reclassificação não está conciliada (VFET); resolva no SAP.")
            val situacao = if (apropriacoes.isNotEmpty()) SituacaoApropriacao.APROPRIADA else SituacaoApropriacao.NAO_APROPRIADA

            val recons = recon.mapNotNull { it.recon }.distinct()
            val membros = recon.map { MembroRedutora(it.transId!!, it.linha!!, it.papel ?: "OUTRO", it.valor ?: BigDecimal.ZERO, it.credito == true) }
            if (situacao == SituacaoApropriacao.APROPRIADA) {
                val temVfet = membros.any { it.papel == "VFET" && !it.credito }
                val temApropriacao = membros.any { it.papel == "APROPRIACAO" && it.credito }
                if (recons.size != 1 || !temVfet || !temApropriacao)
                    bloqueios += Bloqueio("CONCILIACAO_REDUTORA", "A apropriação não está numa conciliação única com a reclassificação " +
                        "(conciliações ${recons.joinToString().ifEmpty { "nenhuma" }}); a devolução é feita manualmente.")
            } else if (recons.isNotEmpty())
                bloqueios += Bloqueio("CONCILIACAO_REDUTORA", "A reclassificação da nota tem conciliação na conta redutora sem apropriação " +
                    "(${recons.joinToString()}); a devolução é feita manualmente.")
            val inesperados = membros.filter {
                it.papel !in PAPEIS_DEBITO + PAPEIS_CREDITO + "ESTORNO" ||
                    (it.papel in PAPEIS_DEBITO && it.credito) || (it.papel in PAPEIS_CREDITO && !it.credito)
            }
            if (inesperados.isNotEmpty())
                bloqueios += Bloqueio("CONCILIACAO_INESPERADA", "A conciliação da apropriação tem lançamentos que o portal não sabe desfazer " +
                    "(${inesperados.joinToString { "${it.transId}/${it.linha}" }}); a devolução é feita manualmente.")

            if (linhas.any { it.origem == "LEGADO" })
                bloqueios += Bloqueio("RECREDITO_LEGADO", "Uma devolução anterior desta nota recreditou o adiantamento pelo processo antigo; " +
                    "a nova devolução é feita manualmente para não creditar o cliente duas vezes.")
            if (periodo?.texto != "N")
                bloqueios += Bloqueio("PERIODO_FECHADO", "O período contábil de hoje (${periodo?.data ?: "?"}) não está aberto para lançamentos.")

            val extras = membros.filter { (it.papel == "SOBRA" || it.papel == "SPREAD") && it.transId !in estornados }
                .map { ExtraPlano(it.papel, it.transId, it.linha, it.valor, it.credito) }
            // O estorno do ganho de sobra / perda de spread com data de hoje ainda nao foi provado em HMG: ate
            // la a devolucao dessas notas e manual, para nao deixar a conta redutora aberta pela metade.
            if (extras.isNotEmpty())
                bloqueios += Bloqueio("EXTRA_NAO_VALIDADO", "A apropriação desta nota tem ganho de sobra ou perda de spread " +
                    "(lançamentos ${extras.joinToString { it.transId.toString() }}); por enquanto a devolução é feita manualmente no SAP.")

            return PlanoApropriacao(situacao, vfet, codigoReclassificacao, apropriacao, saques, recons.singleOrNull(),
                membros, extras, devolucoes, periodo?.data, bloqueios)
        }

        /** SHA-256 (32 hex) de um texto canonico. */
        fun hash(texto: String): String =
            MessageDigest.getInstance("SHA-256").digest(texto.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
    }
}
