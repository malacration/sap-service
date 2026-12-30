package br.andrew.sap.services.uzzipay

import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.exceptions.PixPaymentAmountExceededException
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.model.uzzipay.SituacaoBaixaPix
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.AccountsReceivableService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

@Service
class PixPaymentVerificationService(
    private val transactionsPixService: TransactionsPixService,
    private val accountsReceivableService: AccountsReceivableService,
    private val odbc: OdbcClient,
    private val travas: TravaContratoVendaFutura
) {
    private val logger = LoggerFactory.getLogger(PixPaymentVerificationService::class.java)

    enum class Resultado { SEM_PAGAMENTO, BAIXADO, CONCILIACAO_MANUAL }

    class Consulta(val transaction: Transaction, val conta: ContaUzziPayPix)

    fun consultar(document: Document, installment: Installment): Consulta {
        val conta = transactionsPixService.getContaBy(document)
        val reference = requireNotNull(installment.U_pix_reference) { "Referência PIX não encontrada" }
        val transacao = transactionsPixService.getBy(reference)
        check(transacao.txId.isNotBlank() && transacao.situacaoPagamentoInformada) {
            "A consulta bancária não confirmou a situação do PIX"
        }
        return Consulta(transacao, conta)
    }

    /** Número do recebimento feito à mão na nota do pedido, no valor deste adiantamento; nulo = segue o caminho normal. */
    fun recebimentoManual(document: DownPayment): String? =
        odbc.consultar(SqlResource.carregar("odbc/adiantamento-pix-recebido-a-mao.sql"), mapOf("adiantamento" to document.docEntry), 10)
            .rows.firstOrNull()?.get("Numero")?.toString()

    /** A parcela está em conciliação manual (M) no banco do SAP: o Service Layer pode devolver a cópia de antes da última gravação. */
    fun emConciliacaoManual(adiantamento: Int, parcela: Int): Boolean =
        odbc.consultar(SqlResource.carregar("odbc/pix-parcela-em-conciliacao.sql"), mapOf("adiantamento" to adiantamento, "parcela" to parcela), 1)
            .rows.isNotEmpty()

    fun baixarSePago(document: Document, installment: Installment, consulta: Consulta): Resultado {
        if (!consulta.transaction.paid) return Resultado.SEM_PAGAMENTO
        val referencia = requireNotNull(installment.U_pix_reference)
        fun recibos() = odbc.consultar(SqlResource.carregar("odbc/pix-recebimentos-por-referencia.sql"),
            mapOf("referencia" to referencia, "transacao" to consulta.transaction.txId), 3).rows.map { it["Cancelado"] == "N" }
        fun conciliar(motivo: String): Resultado {
            installment.U_pix_conciliacao = motivo
            return Resultado.CONCILIACAO_MANUAL
        }
        return travas.executarBaixaPix(referencia) { verificar ->
            val ativos = recibos()
            when {
                ativos.any { it } -> Resultado.BAIXADO
                ativos.isNotEmpty() -> conciliar("PIX pago no banco, mas o recebimento foi cancelado no SAP.")
                document.Cancelled == Cancelled.tYES || document.DocumentStatus == DocumentStatus.bost_Close ||
                    installment.Status == DocumentStatus.bost_Close ->
                    conciliar("PIX pago no banco depois que o documento ou a parcela foi encerrado no SAP.")
                else -> {
                    val excedente = excedente(document, installment, consulta.transaction)?.takeUnless { it.juros }
                    // Um recebimento gravado entre as duas leituras também reduz o saldo.
                    if (excedente != null) return@executarBaixaPix if (recibos().any { it }) Resultado.BAIXADO else conciliar(excedente.motivo)
                    // Pode ser o mesmo dinheiro: um segundo recebimento contaria o pagamento duas vezes.
                    (document as? DownPayment)?.let(::recebimentoManual)?.let {
                        return@executarBaixaPix conciliar("PIX pago no banco, mas o recebimento $it já foi feito à mão na nota, no mesmo valor.")
                    }
                    val aviso = avisoDepoisDoFaturamento(document)
                    verificar()
                    try {
                        accountsReceivableService.baixaPixBy(document, installment, consulta.transaction, consulta.conta, aviso)
                        if (aviso != null) logger.warn("PIX {}: {}", referencia, aviso)
                        Resultado.BAIXADO
                    } catch (e: PixPaymentAmountExceededException) {
                        conciliar(excedente(document, installment, consulta.transaction)?.motivo ?: throw e)
                    }
                }
            }
        }
    }

    /**
     * Vai na observação do próprio recebimento: é gravado junto com ele, uma vez só, e o financeiro o encontra no SAP. Com o pedido ainda
     * aberto, só avisa quando o que falta faturar não usa todo o adiantamento: a sobra não abate sozinha as notas que já saíram.
     */
    private fun avisoDepoisDoFaturamento(document: Document): String? {
        if (document !is DownPayment || document.U_TX_DocTypeRef != DocumentTypes.oOrders.value) return null
        val pedido = document.U_TX_DocEntryRef ?: return null
        val linhas = odbc.consultar(SqlResource.carregar("odbc/pix-notas-do-pedido.sql"), mapOf("pedido" to pedido), 100).rows
        if (linhas.isEmpty()) return null
        fun Map<String, Any?>.valor(campo: String) = checkNotNull(this[campo]).toString().toBigDecimal()
        val adiantamento = "Adiantamento ${document.docNum ?: document.docEntry}"
        fun notas(de: List<Map<String, Any?>>) = "nota ${de.joinToString { it["Nota"].toString() }}"
        if (linhas.any { it.valor("Encerrado").signum() != 0 })
            return "[PIX-CONCILIAR] PIX recebido depois do faturamento do pedido. $adiantamento, ${notas(linhas)}. Abater na nota ou devolver ao cliente.".take(254)
        val saldo = odbc.consultar(SqlResource.carregar("odbc/pix-saldo-pedido.sql"), mapOf("pedido" to pedido), 2).rows.single()
        // o adiantamento deste PIX ainda está aberto e já conta em ValorComprometido
        val sobra = (saldo.valor("ValorComprometido") - saldo.valor("ValorEmAberto")).setScale(2, RoundingMode.HALF_UP)
        if (sobra <= SOBRA_IGNORADA) return null
        val aCobrar = linhas.filter { it.valor("EmAberto").signum() > 0 }.ifEmpty { linhas }
        return ("[PIX-CONCILIAR] Sobram R$ ${sobra.toPlainString().replace('.', ',')} deste PIX depois do que falta faturar no pedido. " +
            "$adiantamento. Abater na nota já emitida ou devolver ao cliente: ${notas(aCobrar)}.").take(254)
    }

    private class Excedente(val motivo: String, val juros: Boolean)

    /**
     * Pago acima do que falta na parcela, com o valor a conferir; nulo = cabe no saldo. O PIX de parcela vencida cobra juros: o SAP
     * aceita o valor inteiro, quita a parcela e lança a diferença como juros recebidos. É esse o caso quando nada mais foi pago na
     * parcela e o recebido não passa do valor escrito no código do PIX (código que não se lê: quem decide é o SAP). Com o saldo já
     * reduzido por outro pagamento, o SAP lançaria como juros um valor pago a mais.
     */
    private fun excedente(document: Document, installment: Installment, transaction: Transaction): Excedente? {
        val recebido = transaction.receivedAmount?.let { BigDecimal.valueOf(it).setScale(2, RoundingMode.HALF_UP) } ?: return null
        val (sql, parametro) = if (document is DownPayment) "odbc/adiantamento-saldo-parcelas.sql" to "adiantamento"
            else "odbc/fatura-saldo-parcelas.sql" to "nota"
        val saldo = odbc.consultar(SqlResource.carregar(sql), mapOf(parametro to document.docEntry), 1000).rows
            .singleOrNull { it["Parcela"].toString().toBigDecimal().intValueExact() == installment.InstallmentId }
            ?.let { it["Saldo"].toString().toBigDecimal().max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP) }
        checkNotNull(saldo) { "Não foi possível conferir o saldo da parcela ${installment.InstallmentId} do documento ${document.docEntry}." }
        if (recebido <= saldo) return null
        fun valor(v: BigDecimal) = v.toPlainString().replace('.', ',')
        val total = BigDecimal.valueOf(installment.total).setScale(2, RoundingMode.HALF_UP)
        return Excedente(
            "PIX pago acima do saldo: recebido ${valor(recebido)}, saldo ${valor(saldo)}, excedente ${valor(recebido - saldo)}.",
            juros = saldo >= total && installment.valorCobradoPix().let { it == null || recebido <= it },
        )
    }

    /** Consulta pedida por uma pessoa: pago no banco e sem baixa confirmada volta como PENDENTE, e não como erro. */
    fun conferirManualmente(document: Document, installment: Installment): Transaction {
        val consulta = consultar(document, installment)
        return consulta.transaction.also {
            it.situacaoBaixa = try {
                when (baixarSePago(document, installment, consulta)) {
                    Resultado.SEM_PAGAMENTO -> null
                    Resultado.BAIXADO -> SituacaoBaixaPix.BAIXADO
                    Resultado.CONCILIACAO_MANUAL -> SituacaoBaixaPix.CONCILIACAO_MANUAL
                }
            } catch (e: Exception) {
                logger.error("PIX {} pago sem baixa confirmada no documento {}, parcela {}: {}", installment.U_pix_reference,
                    document.docEntry, installment.InstallmentId, detalheFalhaPix(e))
                SituacaoBaixaPix.PENDENTE
            }
        }
    }

    private companion object {
        /** Diferença de arredondamento ao repartir o total do pedido entre as linhas. */
        val SOBRA_IGNORADA: BigDecimal = BigDecimal("0.05")
    }

    fun verificaPixEhBaixa(document: Document, installment: Installment): Transaction {
        val consulta = consultar(document, installment)
        baixarSePago(document, installment, consulta)
        return consulta.transaction
    }
}

internal fun detalheFalhaPix(erro: Exception): String {
    val status = generateSequence<Throwable>(erro) { it.cause }.firstNotNullOfOrNull {
        when (it) {
            is UzziPayTokenException -> it.status
            is UzziPayHttpException -> it.status
            is org.springframework.web.client.RestClientResponseException -> it.statusCode
            else -> null
        }
    }
    return erro.javaClass.simpleName + (status?.let { " HTTP ${it.value()}" } ?: "")
}
