package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.model.sap.comercial.InternalReconciliations
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.model.sap.comercial.ReconciliationRow
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.schedules.futura.memoReclassificacaoEntrega
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/** Linha de lancamento em aberto (JDT1) na conta controle do cliente da nota de entrega. */
data class PartidaAberta(
    val origem: String,
    val documento: Int,
    val transId: Int,
    val linha: Int,
    val shortName: String?,
    val debito: BigDecimal,
    val credito: BigDecimal,
) {
    fun valor(debitoOuCredito: Boolean): ReconciliationRow = valor(if (debitoOuCredito) debito else credito)

    fun valor(quantia: BigDecimal): ReconciliationRow = object : ReconciliationRow {
        override fun transNumReconciliation() = transId
        override fun transRowId() = linha
        override fun reconcileAmount() = quantia.toDouble()
        override fun shortNameReconciliation() = shortName
    }
}

/** Reclassificacao ativa da entrega: TransId e TransCode (VFET, ou VFEC quando apropriada). */
data class Reclassificacao(val transId: Int, val codigo: String) {
    val apropriada get() = codigo == "VFEC"
}

/** Devolucao do portal gravada sem o VFDV: a operacao parou no meio. */
data class DevolucaoPendente(val docEntry: Int, val docNum: String?, val operacao: String?)

/** A entrega ja teve o adiantamento apropriado (VFEC): fora do fluxo do portal, acerto manual. */
class EntregaApropriadaException(mensagem: String) : IllegalStateException(mensagem)

/**
 * Conciliacao da devolucao de uma entrega de venda futura NAO apropriada: debitos em aberto da nota
 * (o saldo que sobrou depois das devolucoes) e de todos os VFDV das devolucoes baseadas nela contra o
 * credito em aberto da reclassificacao (VFET), sempre pelos saldos atuais (BalDueDeb/BalDueCred).
 *
 * Devolucao parcial: nota R$ 22.240,70 com devolucao de R$ 12.623,10 deixa a nota com 9.617,60 em
 * aberto, e o VFDV de 12.623,10 + a nota fecham os 22.240,70 do VFET (contrato 658, filial 2). Antes
 * o schedule lancava o VFDV e nao conciliava nada, e a nota ficava vencida no cliente.
 * Devolucao total: a nota fica zerada pela devolucao e sobra VFDV x VFET. Segunda devolucao: o
 * cancelamento da conciliacao anterior (que tem a nota, o VFDV anterior e o VFET) reabre os tres e
 * entram todos de novo.
 */
object ConciliacaoDevolucaoEntrega {

    private val ORIGENS_DEBITO = setOf("NF", "VFDV")

    /** null = nada em aberto. Qualquer diferenca, ou partida do lado errado, para para analise. */
    fun montar(partidas: List<PartidaAberta>): InternalReconciliations? {
        val inesperadas = partidas.filter {
            (it.origem in ORIGENS_DEBITO && it.credito.signum() != 0) || (it.origem == "VFET" && it.debito.signum() != 0)
        }
        if (inesperadas.isNotEmpty())
            throw IllegalStateException("Partida em aberto no lado inesperado (${inesperadas.joinToString { "${it.origem} ${it.transId}/${it.linha}" }}); confira no SAP")
        val debitos = partidas.filter { it.origem in ORIGENS_DEBITO && it.debito.signum() > 0 }
        val creditos = partidas.filter { it.origem == "VFET" && it.credito.signum() > 0 }
        if (debitos.isEmpty() && creditos.isEmpty())
            return null
        val totalDebito = debitos.fold(BigDecimal.ZERO) { acc, it -> acc + it.debito }.setScale(2, RoundingMode.HALF_UP)
        val totalCredito = creditos.fold(BigDecimal.ZERO) { acc, it -> acc + it.credito }.setScale(2, RoundingMode.HALF_UP)
        if (totalDebito.compareTo(totalCredito) != 0)
            throw IllegalStateException("Nota + estornos em aberto somam R$ $totalDebito e a reclassificacao (VFET) R$ $totalCredito; " +
                "a conciliacao precisa de analise manual")
        return InternalReconciliationsBuilder(debitos.map { it.valor(true) }, creditos.map { it.valor(false) }).build()
    }
}

/**
 * Nota x devolucao (ORIN) quando o SAP nao conciliou a devolucao copiada sozinho: o credito em aberto
 * da devolucao contra o debito em aberto da nota, pelos saldos atuais. Na devolucao parcial e na
 * segunda devolucao o total da nota (ou da parcela) e maior que o saldo, e conciliar pelo total era
 * recusado pelo SAP.
 */
object ConciliacaoNotaDevolucao {
    /** null = a devolucao nao tem credito em aberto (ja conciliada). Debito menor que o credito para. */
    fun montar(partidas: List<PartidaAberta>): InternalReconciliations? {
        val inesperadas = partidas.filter {
            (it.origem == "NF" && it.credito.signum() != 0) || (it.origem == "ORIN" && it.debito.signum() != 0)
        }
        if (inesperadas.isNotEmpty())
            throw IllegalStateException("Partida em aberto no lado inesperado (${inesperadas.joinToString { "${it.origem} ${it.transId}/${it.linha}" }}); confira no SAP")
        val creditos = partidas.filter { it.origem == "ORIN" && it.credito.signum() > 0 }
        val totalCredito = creditos.fold(BigDecimal.ZERO) { acc, it -> acc + it.credito }.setScale(2, RoundingMode.HALF_UP)
        if (totalCredito.signum() == 0) return null
        val debitos = partidas.filter { it.origem == "NF" && it.debito.signum() > 0 }.sortedBy { it.linha }
        val totalDebito = debitos.fold(BigDecimal.ZERO) { acc, it -> acc + it.debito }.setScale(2, RoundingMode.HALF_UP)
        if (totalDebito < totalCredito)
            throw IllegalStateException("A nota tem R$ $totalDebito em aberto e a devolucao R$ $totalCredito; " +
                "a conciliacao nota x devolucao precisa de analise manual")
        var restante = totalCredito
        val linhasDebito = debitos.mapNotNull { d ->
            if (restante.signum() == 0) null
            else d.debito.min(restante).also { restante -= it }.let { d.valor(it) }
        }
        return InternalReconciliationsBuilder(linhasDebito, creditos.map { it.valor(false) }).build()
    }
}

/**
 * Le as partidas, monta e grava a conciliacao, e confere que ficou tudo fechado. Tambem localiza a
 * reclassificacao ativa da entrega pela mesma chave do schedule (Ref1 + Memo; DocNum sozinho se
 * repete entre filiais).
 */
@Service
class ConciliacaoDevolucaoEntregaService(
    private val odbc: OdbcClient,
    private val reconciliacoes: InternalReconciliationsService,
) {

    fun partidas(nota: Int, vfet: Int): List<PartidaAberta> =
        odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-partidas-abertas.sql"),
            mapOf("nota" to nota, "vfet" to vfet), 200).rows.map { partida(it) }

    private fun partida(it: Map<String, Any?>) = PartidaAberta(
        it["Origem"].toString(),
        it["Documento"].toString().toBigDecimal().intValueExact(),
        it["TransId"].toString().toBigDecimal().intValueExact(),
        it["Linha"].toString().toBigDecimal().intValueExact(),
        it["ShortName"]?.toString(),
        it["Debito"]?.toString()?.toBigDecimal() ?: BigDecimal.ZERO,
        it["Credito"]?.toString()?.toBigDecimal() ?: BigDecimal.ZERO,
    )

    fun partidasNotaDevolucao(nota: Int, devolucao: Int): List<PartidaAberta> =
        odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-nota-x-devolucao-abertas.sql"),
            mapOf("nota" to nota, "devolucao" to devolucao), 200).rows.map { partida(it) }

    /** Concilia o credito em aberto da devolucao com o debito em aberto da nota; null se ja estava fechada. */
    fun conciliarNotaDevolucao(nota: Int, devolucao: Int): InternalReconciliations? {
        val conciliacao = ConciliacaoNotaDevolucao.montar(partidasNotaDevolucao(nota, devolucao)) ?: return null
        reconciliacoes.save(conciliacao)
        return conciliacao
    }

    fun devolucoesSemEstorno(nota: Int): List<DevolucaoPendente> =
        odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-portal-sem-estorno.sql"), mapOf("nota" to nota), 50)
            .rows.map { DevolucaoPendente(it["DocEntry"].toString().toBigDecimal().intValueExact(), it["DocNum"]?.toString(),
                it["Operacao"]?.toString()) }

    /** Concilia o que estiver em aberto; null quando nao havia nada. */
    fun conciliar(nota: Int, vfet: Int): InternalReconciliations? {
        val conciliacao = ConciliacaoDevolucaoEntrega.montar(partidas(nota, vfet)) ?: return null
        reconciliacoes.save(conciliacao)
        val restante = partidas(nota, vfet)
        if (restante.isNotEmpty())
            throw IllegalStateException("A conciliacao da devolucao foi gravada mas ainda ha partidas em aberto " +
                "(${restante.joinToString { "${it.origem} ${it.transId}" }}); confira no SAP")
        return conciliacao
    }

    /**
     * Reclassificacao ativa da entrega (VFET, ou VFEC quando apropriada), pela mesma chave do schedule.
     * Nenhuma ou mais de uma = para.
     */
    fun reclassificacao(nota: Invoice): Reclassificacao {
        val ativas = odbc.consultar(SqlResource.carregar("odbc/reclassificacao-entrega-ativa.sql"), mapOf(
            "referencia" to (nota.docNum ?: throw IllegalStateException("Nota sem DocNum")),
            "memo" to memoReclassificacaoEntrega(nota),
        ), 10).rows
        if (ativas.isEmpty())
            throw IllegalStateException("A entrega NF ${nota.docNum} nao tem reclassificacao (VFET) ativa")
        if (ativas.size > 1)
            throw IllegalStateException("A entrega NF ${nota.docNum} tem mais de uma reclassificacao (VFET) ativa; resolva no SAP")
        val ativa = ativas.single()
        return Reclassificacao(ativa["TransId"].toString().toBigDecimal().intValueExact(), ativa["TransCode"].toString())
    }

    /**
     * Como [reclassificacao], mas aceita o VFET lancado antes de 2025-03-24, cujo Memo era o texto fixo
     * [MEMO_RECLASSIFICACAO_LEGADO] (sem contrato nem NF). So e consultado quando a chave atual nao acha
     * nada, e continua exigindo exatamente um: DocNum repetido entre series vira "mais de um" e para.
     */
    fun reclassificacaoComLegado(nota: Invoice): Reclassificacao {
        val referencia = nota.docNum ?: throw IllegalStateException("Nota sem DocNum")
        fun ativas(memo: String) = odbc.consultar(SqlResource.carregar("odbc/reclassificacao-entrega-ativa.sql"),
            mapOf("referencia" to referencia, "memo" to memo), 10).rows
        val ativas = ativas(memoReclassificacaoEntrega(nota)).ifEmpty { ativas(MEMO_RECLASSIFICACAO_LEGADO) }
        if (ativas.isEmpty())
            throw IllegalStateException("A entrega NF ${nota.docNum} nao tem reclassificacao (VFET) ativa")
        if (ativas.size > 1)
            throw IllegalStateException("A entrega NF ${nota.docNum} tem mais de uma reclassificacao (VFET) ativa; resolva no SAP")
        val ativa = ativas.single()
        return Reclassificacao(ativa["TransId"].toString().toBigDecimal().intValueExact(), ativa["TransCode"].toString())
    }

    /** TransId do VFET ativo da entrega. VFEC = apropriada; nenhum ou mais de um = para. */
    fun vfetAtivo(nota: Invoice): Int {
        val ativas = odbc.consultar(SqlResource.carregar("odbc/reclassificacao-entrega-ativa.sql"), mapOf(
            "referencia" to (nota.docNum ?: throw IllegalStateException("Nota sem DocNum")),
            "memo" to memoReclassificacaoEntrega(nota),
        ), 10).rows
        if (ativas.any { it["TransCode"].toString() == "VFEC" })
            throw EntregaApropriadaException("A entrega NF ${nota.docNum} ja teve o adiantamento apropriado; a devolucao e feita manualmente no SAP")
        if (ativas.isEmpty())
            throw IllegalStateException("A entrega NF ${nota.docNum} nao tem reclassificacao (VFET) ativa")
        if (ativas.size > 1)
            throw IllegalStateException("A entrega NF ${nota.docNum} tem mais de uma reclassificacao (VFET) ativa; resolva no SAP")
        return ativas.single()["TransId"].toString().toBigDecimal().intValueExact()
    }
}

/** Memo dos VFET lancados antes de 2025-03-24 (757eab17): texto fixo, sem contrato nem NF. */
const val MEMO_RECLASSIFICACAO_LEGADO = "Reclassificação entrega de mercadoria venda futura"
