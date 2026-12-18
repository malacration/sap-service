package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.adiantamento.ApropriacaoAdiantamento
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.ApropriacaoVendaFuturaService
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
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
 * adiantamentos abertos do contrato, tolerancia de sobra so quando nenhuma outra entrega pode usar o saldo,
 * e a apropriacao tudo ou nada. Os adiantamentos da apropriacao cancelada vem primeiro.
 *
 * Idempotente: cada passo e conferido pelos saldos em aberto no SAP. A apropriacao nova e o ganho da sobra
 * entram num changeset; a conciliacao e o VFEC, noutro. Se a operacao cair entre os dois, a nova tentativa
 * acha a apropriacao com credito em aberto e so concilia.
 */
@Service
class ApropriacaoDevolucaoService(
    private val odbc: OdbcClient,
    private val adiantamentos: DownPaymentService,
    private val apropriacaoService: ApropriacaoVendaFuturaService,
    private val sobraService: SobraAdiantamentoVendaFuturaService,
    private val batch: BatchService,
    private val invoices: InvoiceService,
    private val reconciliacoes: InternalReconciliationsService,
    private val lancamentos: JournalEntriesService,
    @Value("\${venda-futura.conta-controle:}") private val contaControle: String,
) {
    private val logger = LoggerFactory.getLogger(ApropriacaoDevolucaoService::class.java)

    /** Plano da apropriacao da nota. Falha na consulta vira bloqueio (fail closed). */
    fun planejar(nota: Int, vfet: Int, codigoReclassificacao: String): PlanoApropriacao = try {
        require(contaControle.isNotBlank()) { "venda-futura.conta-controle nao configurada" }
        val linhas = odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-apropriacao.sql"),
            mapOf("nota" to nota, "vfet" to vfet, "conta" to contaControle), 500).rows.map { LinhaPlanoApropriacao.de(it) }
        PlanoApropriacao.de(linhas, vfet, codigoReclassificacao)
    } catch (e: Exception) {
        logger.warn("Nao foi possivel montar o plano da apropriacao da nota {}", nota, e)
        PlanoApropriacao(SituacaoApropriacao.NAO_APROPRIADA, vfet, codigoReclassificacao, null, listOf(), null, listOf(),
            listOf(), listOf(), null, listOf(Bloqueio("CONSULTA_APROPRIACAO", "Não foi possível conferir a apropriação da nota; tente de novo.")))
    }

    fun partidasRedutora(nota: Int, vfet: Int): List<PartidaRedutora> =
        odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-partidas-redutora.sql"),
            mapOf("nota" to nota, "vfet" to vfet, "conta" to contaControle), 200).rows.map { PartidaRedutora.de(it) }

    /**
     * Passo k. [codigoReclassificacao] le o TransCode atual do VFET (VFET depois do changeset da
     * devolucao). [originais] = adiantamentos da apropriacao cancelada, sacados primeiro. [referencia]
     * (DocNum da devolucao) vai no memo do ganho da sobra, unico por devolucao.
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
        // duas voltas no maximo: reapropria e, na volta seguinte, concilia o que a reapropriacao abriu
        repeat(2) {
            val plano = planejar(docEntry, vfet, codigoReclassificacao())
            plano.bloqueios.firstOrNull { it.codigo == "CONSULTA_APROPRIACAO" }?.let { throw IllegalStateException(it.mensagem) }
            val saldo = (totalNota - plano.totalDevolvido).setScale(2, RoundingMode.HALF_UP)
            if (saldo.signum() < 0)
                throw IllegalStateException("As devolucoes da nota ${nota.docNum} passam do total da nota; confira no SAP")
            when (val acao = ConciliacaoRedutoraDevolucao.montar(partidasRedutora(docEntry, vfet), saldo)) {
                is AcaoRedutora.Nada -> return ResultadoRedutora(plano.apropriacao?.takeIf { it.operacao == operacao }
                    ?.let { DocumentoGerado("APROPRIACAO", it.docEntry, it.docNum?.toIntOrNull()) },
                    plano.apropriacao?.takeIf { it.operacao == operacao }?.valor ?: BigDecimal.ZERO)
                is AcaoRedutora.Fechar -> {
                    verificar()
                    conciliar(acao, vfet, acao.comApropriacao && codigoReclassificacao() == TransactionCodeTypes.VFET.toString())
                    val apropriacao = plano.apropriacao.takeIf { acao.comApropriacao }
                    return ResultadoRedutora(apropriacao?.let { DocumentoGerado("APROPRIACAO", it.docEntry, it.docNum?.toIntOrNull()) },
                        apropriacao?.valor ?: BigDecimal.ZERO)
                }
                is AcaoRedutora.Reapropriar -> {
                    val aviso = reapropriar(nota, vfet, acao.valor, operacao, originais, referencia, verificar)
                    if (aviso != null) return ResultadoRedutora(avisos = listOf(aviso))
                }
            }
        }
        throw IllegalStateException("A reapropriacao do saldo da nota ${nota.docNum} foi gravada mas a conciliacao nao fechou; confira no SAP")
    }

    /** null = gravou a apropriacao (e o ganho); texto = aviso, nada gravado. */
    private fun reapropriar(nota: Invoice, vfet: Int, valor: BigDecimal, operacao: String, originais: List<Int>, referencia: String,
                            verificar: () -> Unit): String? {
        val ordem = originais.withIndex().associate { it.value to it.index }
        val abertos = adiantamentos.adiantamentosAbertos(nota).sortedBy { ordem[it.docEntry] ?: Int.MAX_VALUE }
        val resultado = ApropriacaoAdiantamento(nota, abertos, sobraService.toleranciaPara(nota), valor).calcular()
        if (resultado.diferenca.signum() != 0 || resultado.downPayments.isEmpty()) {
            logger.info("Saldo de R$ {} da NF {} (contrato {}) sem adiantamento que cubra; fica para a baixa manual",
                valor, nota.docNum, nota.U_venda_futura)
            return "Saldo de R$ ${valor.setScale(2, RoundingMode.HALF_UP).toPlainString()} da nota ${nota.docNum} aguarda baixa manual: " +
                "os adiantamentos do contrato não cobrem esse valor."
        }
        val lote = BatchList()
        if (resultado.sobra.signum() > 0)
            lote.add(BatchMethod.POST, sobraService.montarGanho(nota, resultado.sobra,
                "${sobraService.memoGanho(nota)} D$referencia".take(50)), lancamentos)
        lote.add(BatchMethod.POST, apropriacaoService.montarApropriacao(nota, vfet, resultado.downPayments,
            "Saldo da devolucao $referencia", operacao), invoices)
        verificar()
        batch.run(lote)
        logger.info("Saldo de R$ {} da NF {} (contrato {}) reapropriado pela operacao {} (sobra R$ {})",
            valor, nota.docNum, nota.U_venda_futura, operacao, resultado.sobra)
        return null
    }

    private fun conciliar(acao: AcaoRedutora.Fechar, vfet: Int, marcarVfec: Boolean) {
        val conciliacao = InternalReconciliationsBuilder(acao.debitos.map { it.valor() }, acao.creditos.map { it.valor() }).build()
        val lote = BatchList().add(BatchMethod.POST, conciliacao, reconciliacoes)
        if (marcarVfec)
            lote.add(BatchMethod.PATCH, UpdateTransactionCode(vfet.toString(), TransactionCodeTypes.VFEC), lancamentos)
        batch.run(lote)
    }
}
