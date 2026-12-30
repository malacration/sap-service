package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.services.comercial.emReais
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.adiantamento.ApropriacaoAdiantamento
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.ApropriacaoVendaFuturaService
import br.andrew.sap.services.comercial.CodigoReclassificacao
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/** Resultado do lado da redutora (passo k da devolucao). */
data class ResultadoRedutora(
    val apropriacao: DocumentoGerado? = null,
    val valorReapropriado: BigDecimal = BigDecimal.ZERO,
    val avisos: List<String> = emptyList(),
)

/**
 * Leitura do plano da apropriacao (PlanoApropriacao) e fechamento do lado da conta redutora depois da
 * devolucao, com a reapropriacao do saldo que fica na nota (estrategia S1, decisoes do usuario de
 * 2026-12-18: o saldo de QUALQUER nota com devolucao parcial e reapropriado quando as regras atuais de
 * apropriacao permitem; se os adiantamentos nao cobrem, a operacao termina com aviso e o saldo fica para a
 * baixa manual).
 *
 * Mesmas regras do schedule (ConciliacaoVendaFuturaSchedule / SobraAdiantamentoVendaFuturaService):
 * adiantamentos abertos do contrato e apropriacao tudo ou nada; a sobra fica no adiantamento do cliente. Os
 * adiantamentos da apropriacao cancelada vem primeiro.
 *
 * Idempotente: cada passo e conferido pelos saldos em aberto no SAP. A apropriacao nova entra num changeset;
 * a conciliacao e o VFEC, noutro. Se a operacao cair entre os dois, a nova tentativa
 * acha a apropriacao com credito em aberto e so concilia.
 */
@Service
class ApropriacaoDevolucaoService(
    private val odbc: OdbcClient,
    private val adiantamentos: DownPaymentService,
    private val apropriacaoService: ApropriacaoVendaFuturaService,
    private val batch: BatchService,
    private val invoices: InvoiceService,
    private val reconciliacoes: InternalReconciliationsService,
    private val lancamentos: JournalEntriesService,
    @Value("\${venda-futura.conta-controle:}") private val contaControle: String,
    @Value("\${venda-futura.conta-perda-spread:}") private val contaPerda: String,
) {
    private val logger = LoggerFactory.getLogger(ApropriacaoDevolucaoService::class.java)

    /** Plano da apropriacao da nota. Falha na consulta vira bloqueio (fail closed). */
    fun planejar(nota: Int, vfet: Int, codigoReclassificacao: String): PlanoApropriacao = try {
        require(contaControle.isNotBlank()) { "venda-futura.conta-controle não configurada" }
        val linhas = odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-apropriacao.sql"),
            mapOf("nota" to nota, "vfet" to vfet, "conta" to contaControle), 500).rows.map { LinhaPlanoApropriacao.de(it) }
        PlanoApropriacao.de(linhas, vfet, codigoReclassificacao)
    } catch (e: Exception) {
        logger.warn("Nao foi possivel montar o plano da apropriacao da nota {}", nota, e)
        PlanoApropriacao(SituacaoApropriacao.NAO_APROPRIADA, vfet, codigoReclassificacao, null, listOf(), null, listOf(),
            listOf(), listOf(), null, listOf(Bloqueio("CONSULTA_APROPRIACAO", "Não foi possível conferir a apropriação da nota; tente novamente.")))
    }

    /** O SAP nao deixa trocar o codigo deste lancamento; ver [CodigoReclassificacao]. */
    fun mesBloqueado(lancamento: Int): Boolean = lancamento in CodigoReclassificacao.mesesBloqueados(odbc, listOf(lancamento))

    fun partidasRedutora(nota: Int, vfet: Int): List<PartidaRedutora> =
        odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-partidas-redutora.sql"),
            mapOf("nota" to nota, "vfet" to vfet, "conta" to contaControle), 200).rows.map { PartidaRedutora.de(it) }

    /**
     * Passo k. [codigoReclassificacao] le o TransCode atual do VFET (VFET depois do changeset da
     * devolucao). [originais] = adiantamentos da apropriacao cancelada, sacados primeiro. [referencia]
     * (DocNum da devolucao) vai no memo da apropriacao.
     */
    fun fecharRedutora(
        nota: Invoice,
        vfet: Int,
        operacao: String,
        originais: List<Int>,
        referencia: String,
        codigoReclassificacao: () -> String,
        verificar: () -> Unit,
    ): ResultadoRedutora {
        val docEntry = nota.docEntry ?: throw IllegalStateException("Nota sem DocEntry")
        val totalNota = BigDecimal(nota.DocTotal ?: throw IllegalStateException("Nota ${nota.docNum} sem total"))
        val avisos = mutableListOf<String>()
        // duas voltas no maximo: reapropria (ou absorve centavos) e, na volta seguinte, concilia o que isso abriu
        repeat(2) {
            val plano = planejar(docEntry, vfet, codigoReclassificacao())
            plano.bloqueios.firstOrNull { it.codigo == "CONSULTA_APROPRIACAO" }?.let { throw IllegalStateException(it.mensagem) }
            var saldo = (totalNota - plano.totalDevolvido).setScale(2, RoundingMode.HALF_UP)
            if (saldo.signum() < 0) {
                if (!CentavosDevolucao.residuo(saldo.negate()))
                    throw IllegalStateException("As devoluções da nota ${nota.docNum} passam do total da nota; confira no SAP")
                avisos += "As devoluções da nota ${nota.docNum} passam dela em ${saldo.negate().emReais()} por arredondamento; " +
                    "a diferença fica como crédito do cliente na devolução."
                saldo = BigDecimal.ZERO.setScale(2)
            }
            when (val acao = ConciliacaoRedutoraDevolucao.montar(partidasRedutora(docEntry, vfet), saldo)) {
                is AcaoRedutora.Nada -> return ResultadoRedutora(plano.apropriacao?.takeIf { it.operacao == operacao }
                    ?.let { DocumentoGerado("APROPRIACAO", it.docEntry, it.docNum?.toIntOrNull()) },
                    plano.apropriacao?.takeIf { it.operacao == operacao }?.valor ?: BigDecimal.ZERO, avisos.distinct())
                is AcaoRedutora.Fechar -> {
                    verificar()
                    conciliar(acao, vfet, acao.comApropriacao && codigoReclassificacao() == TransactionCodeTypes.VFET.toString())
                    val apropriacao = plano.apropriacao.takeIf { acao.comApropriacao }
                    return ResultadoRedutora(apropriacao?.let { DocumentoGerado("APROPRIACAO", it.docEntry, it.docNum?.toIntOrNull()) },
                        apropriacao?.valor ?: BigDecimal.ZERO, avisos.distinct())
                }
                is AcaoRedutora.Absorver -> {
                    absorver(nota, acao.valor, referencia, verificar)?.let { return ResultadoRedutora(avisos = listOf(it)) }
                    avisos += "Diferença de arredondamento de ${acao.valor.emReais()} da nota ${nota.docNum} lançada na conta de perda."
                }
                is AcaoRedutora.Reapropriar -> {
                    val aviso = reapropriar(nota, vfet, acao.valor, operacao, originais, referencia, verificar)
                    if (aviso != null) return ResultadoRedutora(avisos = listOf(aviso))
                }
            }
        }
        throw IllegalStateException("O acerto do saldo da nota ${nota.docNum} foi gravado, mas a conciliação não fechou; confira no SAP")
    }

    /** null = gravou a perda; texto = aviso, nada gravado. Se parar depois daqui, a nova tentativa acha a perda em aberto e so concilia. */
    private fun absorver(nota: Invoice, valor: BigDecimal, referencia: String, verificar: () -> Unit): String? {
        val perda = try {
            check(contaPerda.isNotBlank()) { "venda-futura.conta-perda-spread não configurada" }
            lancamentoPerdaCentavos(nota, valor, contaPerda, contaControle,
                "Ajuste de spread na baixa manual da venda futura. NF Num ${nota.docNum} | Cont ${nota.U_venda_futura} | " +
                    "Arredondamento da devolucao $referencia")
        } catch (e: IllegalStateException) {
            return "Diferença de arredondamento de ${valor.emReais()} da nota ${nota.docNum} aguarda baixa manual: ${e.message}."
        }
        verificar()
        rodarDepoisDaDevolucao(BatchList().add(BatchMethod.POST, perda, lancamentos))
        return null
    }

    /** null = gravou a apropriacao; texto = aviso, nada gravado. */
    private fun reapropriar(nota: Invoice, vfet: Int, valor: BigDecimal, operacao: String, originais: List<Int>, referencia: String,
                            verificar: () -> Unit): String? {
        val ordem = originais.withIndex().associate { it.value to it.index }
        val abertos = adiantamentos.adiantamentosAbertos(nota).sortedBy { ordem[it.docEntry] ?: Int.MAX_VALUE }
        val resultado = ApropriacaoAdiantamento(nota, abertos, valor).calcular()
        if (resultado.diferenca.signum() != 0 || resultado.downPayments.isEmpty()) {
            logger.info("Saldo de R$ {} da NF {} (contrato {}) sem adiantamento que cubra; fica para a baixa manual",
                valor, nota.docNum, nota.U_venda_futura)
            return "Saldo de ${valor.emReais()} da nota ${nota.docNum} aguarda baixa manual: " +
                "os adiantamentos do contrato não cobrem esse valor."
        }
        val lote = BatchList()
        lote.add(BatchMethod.POST, apropriacaoService.montarApropriacao(nota, vfet, resultado.downPayments,
            "Saldo da devolucao $referencia", operacao), invoices)
        verificar()
        rodarDepoisDaDevolucao(lote)
        logger.info("Saldo de R$ {} da NF {} (contrato {}) reapropriado pela operacao {}",
            valor, nota.docNum, nota.U_venda_futura, operacao)
        return null
    }

    /**
     * Este passo roda depois da ORIN gravada: a recusa do SAP aqui nao pode virar "nada foi gravado" no executor
     * (BatchRecusadoException), senao o usuario faria a devolucao de novo a mao.
     */
    private fun rodarDepoisDaDevolucao(lote: BatchList) {
        try {
            batch.run(lote)
        } catch (e: br.andrew.sap.services.batch.BatchRecusadoException) {
            throw IllegalStateException("A devolução já foi gravada no SAP, mas o acerto do adiantamento foi recusado: " +
                "${e.message}. Repita a operação com a mesma confirmação ou procure o financeiro; não faça outra devolução.", e)
        }
    }

    private fun conciliar(acao: AcaoRedutora.Fechar, vfet: Int, marcarVfec: Boolean) {
        val conciliacao = InternalReconciliationsBuilder(acao.debitos.map { it.valor() }, acao.creditos.map { it.valor() }).build()
        val lote = BatchList().add(BatchMethod.POST, conciliacao, reconciliacoes)
        if (marcarVfec && !mesBloqueado(vfet))
            lote.add(BatchMethod.PATCH, UpdateTransactionCode(vfet.toString(), TransactionCodeTypes.VFEC), lancamentos)
        rodarDepoisDaDevolucao(lote)
    }
}
