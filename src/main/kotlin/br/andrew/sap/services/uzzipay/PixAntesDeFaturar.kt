package br.andrew.sap.services.uzzipay

import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.uzzipay.SituacaoBaixaPix
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Consulta no banco o PIX em aberto dos pedidos que vão ser faturados. O que já foi pago é baixado agora, para a nota abater.
 * Banco fora do ar não segura o faturamento: se o PIX entrar depois, o recebimento nasce com o aviso para o financeiro.
 */
@Service
class PixAntesDeFaturar(
    private val odbc: OdbcClient,
    private val adiantamentos: DownPaymentService,
    private val pix: PixPaymentVerificationService,
    private val travas: TravaContratoVendaFutura,
) {
    private val logger = LoggerFactory.getLogger(PixAntesDeFaturar::class.java)

    /** Pedidos com PIX pago no banco cuja baixa não foi confirmada, com o número dos adiantamentos: faturá-los agora cobraria de novo. */
    fun conferir(pedidos: List<Int>): Map<Int, List<String>> {
        if (pedidos.isEmpty()) return emptyMap()
        fun numero(valor: Any?) = valor.toString().toBigDecimal().intValueExact()
        return odbc.consultar(SqlResource.carregar("odbc/pix-pendente-pedidos.sql"), mapOf("pedidos" to pedidos), 1000).rows
            .map { numero(it["Pedido"]) to numero(it["Adiantamento"]) }
            .mapNotNull { (pedido, adiantamento) ->
                travas.executarPixPedido(pedido) { baixaPendente(pedido, adiantamento, it) }?.let { pedido to it }
            }.groupBy({ it.first }, { it.second })
    }

    /** O número do adiantamento que ficou sem baixa confirmada; nulo = nada segura o pedido. */
    private fun baixaPendente(pedido: Int, docEntry: Int, verificar: () -> Unit): String? {
        val adiantamento = adiantamentos.getById(docEntry).tryGetValue<DownPayment>()
        if (adiantamento.DocumentStatus != DocumentStatus.bost_Open || adiantamento.Cancelled == Cancelled.tYES) return null
        if (pix.recebimentoManual(adiantamento) != null) return null
        return adiantamento.documentInstallments.orEmpty()
            .filter { !it.U_pix_reference.isNullOrBlank() && it.Status != DocumentStatus.bost_Close }
            .map { parcela ->
                verificar()
                val situacao = try {
                    pix.conferirManualmente(adiantamento, parcela).situacaoBaixa
                } catch (e: Exception) {
                    logger.warn("Pedido {} segue para faturamento sem consultar o PIX {} do adiantamento {}: {}",
                        pedido, parcela.U_pix_reference, docEntry, detalheFalhaPix(e))
                    null
                }
                if (situacao == SituacaoBaixaPix.CONCILIACAO_MANUAL)
                    logger.warn("Pedido {} segue para faturamento com o PIX {} do adiantamento {} em conciliação manual. {}",
                        pedido, parcela.U_pix_reference, docEntry, parcela.U_pix_conciliacao)
                situacao == SituacaoBaixaPix.PENDENTE
            }.any { it }.let { pendente -> if (pendente) adiantamento.docNum ?: docEntry.toString() else null }
    }
}
