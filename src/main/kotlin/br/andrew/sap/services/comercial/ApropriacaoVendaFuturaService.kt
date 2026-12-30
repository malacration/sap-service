package br.andrew.sap.services.comercial

import JournalEntry
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.devolucao.v2.AcaoRedutora
import br.andrew.sap.services.comercial.devolucao.v2.ConciliacaoRedutoraDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.PartidaRedutora
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Monta a nota de apropriação de adiantamento contra uma entrega de venda futura já reclassificada
 * (VFET) e reconcilia as duas, virando VFEC. Extraído de ConciliacaoVendaFuturaSchedule para ser
 * reaproveitado tanto pelo schedule automático (match exato) quanto pela baixa manual com spread
 * (BaixaSpreadVendaFuturaService), que informa o lançamento da perda para fechar uma diferença de centavos.
 */
@Service
class ApropriacaoVendaFuturaService(
    val invoiceService: InvoiceService,
    val journalEntriesService: JournalEntriesService,
    val internalReconciliationsService: InternalReconciliationsService,
    val batchService: BatchService,
    val odbc: OdbcClient,
    @Value("\${venda-futura.adiantamento-item:}") val itemConciliacaoVendaFutura: String,
    @Value("\${venda-futura.sequencia_adiantamento:-1}") val sequenceCode: Int,
    @Value("\${venda-futura.utilizacao.baixa:9}") val usage: Int,
    @Value("\${venda-futura.conta-controle:}") val contaControle: String
) {
    val logger: Logger = LoggerFactory.getLogger(ApropriacaoVendaFuturaService::class.java)

    /**
     * Apropria a entrega e concilia. [ajuste] = perda do spread (AROU), gravada no mesmo changeset da apropriacao:
     * as duas entram ou nenhuma entra.
     *
     * A conciliacao precisa do TransId da apropriacao ja gravada, por isso e um segundo passo. Se a operacao parar
     * entre os dois (queda, timeout), a apropriacao fica ativa com credito em aberto e a proxima chamada so concilia
     * ([retomar]).
     */
    fun conciliar(
        invoice: Invoice,
        journalReclassificado: JournalEntry,
        downPayments: List<DownPaymentsToDraw>,
        ajuste: JournalEntry? = null,
        notaAdicionalMemo: String? = null,
        verificarEntregaAutomatica: Boolean = false
    ): Document {
        if (itemConciliacaoVendaFutura.isBlank() || contaControle.isBlank() || sequenceCode <= 0)
            throw Exception("Configuração de venda-futura (adiantamento-item/conta-controle/sequencia_adiantamento) ausente neste ambiente")

        retomar(invoice, journalReclassificado)?.let { return it }

        val apropriacao = montarApropriacao(invoice, journalReclassificado.JdtNum, downPayments, notaAdicionalMemo)
        if (verificarEntregaAutomatica) verificarEntregaAutomatica(invoice)
        conferirFechamento(invoice, journalReclassificado, downPayments, ajuste)
        if (ajuste == null) invoiceService.save(apropriacao)
        else batchService.run(BatchList()
            .add(BatchMethod.POST, ajuste, journalEntriesService)
            .add(BatchMethod.POST, apropriacao, invoiceService))

        return retomar(invoice, journalReclassificado) ?: throw IllegalStateException(
            "A apropriação da NF ${invoice.docNum} foi enviada ao SAP mas não foi encontrada; confira no SAP antes de repetir")
    }

    /**
     * Termina uma apropriacao ja gravada e ainda nao conciliada, pelos saldos em aberto na conta redutora. null = a
     * nota nao tem apropriacao ativa.
     *
     * A apropriacao e uma so por entrega. Sem esta checagem, cada VFET da mesma nota gerava a sua: contrato 342,
     * NF 72733, apropriada duas vezes (72736 e 72737) e o adiantamento do cliente consumido em dobro. Qualquer
     * apropriacao ativa que nao feche exatamente com o que esta em aberto para com [EntregaJaApropriadaException].
     * A SBO_SP_VALIDACAO_VENDA_FUTURA (sap-sql) tambem barra no SAP.
     */
    fun retomar(invoice: Invoice, journalReclassificado: JournalEntry): Document? {
        val ativas = apropriacoesAtivas(invoice)
        if (ativas.isEmpty()) return null
        val vfet = journalReclassificado.JdtNum ?: throw IllegalStateException("Reclassificação sem TransId")
        val partidas = if (ativas.size == 1) partidasRedutora(invoice, vfet) else listOf()
        val fechar = try {
            ConciliacaoRedutoraDevolucao.montar(partidas, BigDecimal.ZERO) as? AcaoRedutora.Fechar
        } catch (e: IllegalStateException) {
            logger.info("Apropriacao da NF {} nao fecha com a reclassificacao {}: {}", invoice.docNum, vfet, e.message)
            null
        }
        if (fechar == null || !fechar.comApropriacao)
            throw EntregaJaApropriadaException(
                "A entrega NF ${invoice.docNum} do contrato [${invoice.U_venda_futura}] já foi apropriada " +
                    "(${ativas.joinToString { it.DocNum }}). O lançamento $vfet não será apropriado de novo.")
        fechar(invoice, vfet, ativas.single(), fechar)
        return invoiceService.getById(ativas.single().DocEntry).tryGetValue<Document>()
    }

    /** Antes de gravar: apropriacao que nao fecharia com a redutora (ajuste antigo solto, por exemplo) ficaria pela metade. */
    private fun conferirFechamento(invoice: Invoice, journal: JournalEntry, downPayments: List<DownPaymentsToDraw>, ajuste: JournalEntry?) {
        val partidas = partidasRedutora(invoice, journal.JdtNum ?: throw IllegalStateException("Reclassificação sem TransId"))
        val aberto = partidas.fold(BigDecimal.ZERO) { total, it -> total + it.debito - it.credito }
        val perda = ajuste?.journalEntryLines.orEmpty().filter { it.AccountCode == contaControle }
            .fold(BigDecimal.ZERO) { total, it -> total + BigDecimal.valueOf(it.Credit) }
        val saque = downPayments.fold(BigDecimal.ZERO) { total, it -> total + (it.grossAmountToDraw ?: BigDecimal.ZERO) }
        check(aberto.compareTo(saque + perda) == 0) {
            "A conta redutora da NF ${invoice.docNum} tem ${aberto.emReaisComNatureza()} em aberto e a apropriação seria de ${(saque + perda).emReais()}; " +
                "nada foi gravado, confira no SAP"
        }
    }

    private fun partidasRedutora(invoice: Invoice, vfet: Int): List<PartidaRedutora> =
        odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-partidas-redutora.sql"),
            mapOf("nota" to invoice.docEntry, "vfet" to vfet, "conta" to contaControle), 200).rows.map { PartidaRedutora.de(it) }

    private fun fechar(invoice: Invoice, vfet: Int, ativa: ApropriacaoAtiva, acao: AcaoRedutora.Fechar) {
        val conciliacao = InternalReconciliationsBuilder(acao.debitos.map { it.valor() }, acao.creditos.map { it.valor() }).build()
        val lote = BatchList().add(BatchMethod.POST, conciliacao, internalReconciliationsService)
        // mes bloqueado: so concilia, o rotulo fica VFET e a leitura trata a entrega como apropriada (CodigoReclassificacao)
        if (vfet !in CodigoReclassificacao.mesesBloqueados(odbc, listOf(vfet)))
            lote.add(BatchMethod.PATCH, UpdateTransactionCode(vfet.toString(), TransactionCodeTypes.VFEC), journalEntriesService)
        try {
            batchService.run(lote)
        } catch (e: BatchRecusadoException) {
            // So a recusa garante que nada entrou. Timeout ou queda: a conciliacao pode ter sido gravada, e cancelar
            // a apropriacao aqui deixaria a reclassificacao em VFEC sem apropriacao.
            logger.error("Conciliacao recusada: contrato={}, NF={}, apropriacao={}, VFET={}, partidas={}",
                invoice.U_venda_futura, invoice.docNum, ativa.DocEntry, vfet, acao.debitos + acao.creditos)
            // Com ajuste de spread, cancelar so a apropriacao deixaria o ajuste solto: fica tudo para a proxima tentativa.
            if (acao.debitos.any { it.origem != "VFET" } || acao.creditos.any { it.origem !in setOf("APROPRIACAO", "VFDV") })
                throw IllegalStateException("A apropriação ${ativa.DocNum} e o ajuste da NF ${invoice.docNum} foram gravados, " +
                    "mas o SAP recusou a conciliação: ${e.message}. Repita a baixa para concluir.", e)
            try {
                invoiceService.cancel(ativa.DocEntry)
            } catch (falha: Exception) {
                e.addSuppressed(falha)
                throw IllegalStateException("O SAP recusou a conciliação da NF ${invoice.docNum} e a apropriação ${ativa.DocNum} " +
                    "não pôde ser cancelada; ela continua ativa e será conciliada na próxima tentativa.", e)
            }
            throw Exception("Não foi possível realizar a reconciliação, fazendo o cancelamento da apropriação do adiantamento", e)
        }
    }

    /**
     * Nota de apropriacao (item de adiantamento a preco 0, saca [downPayments]) contra a entrega [invoice].
     * [operacaoPortal]: a reapropriacao do saldo feita por uma devolucao do portal grava a operacao, para a
     * nova tentativa achar a apropriacao em vez de fazer outra.
     */
    fun montarApropriacao(
        invoice: Invoice,
        lancamentoReclassificacao: Int?,
        downPayments: List<DownPaymentsToDraw>,
        notaAdicionalMemo: String? = null,
        operacaoPortal: String? = null,
    ): Invoice {
        if (itemConciliacaoVendaFutura.isBlank() || contaControle.isBlank() || sequenceCode <= 0)
            throw Exception("Configuração de venda-futura (adiantamento-item/conta-controle/sequencia_adiantamento) ausente neste ambiente")
        return Invoice(
            invoice.CardCode, null,
            listOf(Product(itemConciliacaoVendaFutura, "1",
                "0",
                usage).also {
                it.U_preco_base = 1.0
            }),
            invoice.getBPL_IDAssignedToInvoice()
        ).also {
            it.downPaymentsToDraw = downPayments
            it.U_venda_futura = invoice.U_venda_futura
            it.controlAccount = contaControle
            it.SequenceCode = sequenceCode
            it.salesPersonCode = invoice.salesPersonCode
            it.journalMemo = "Apropriacao adt Com LC $lancamentoReclassificacao da entrega. NF ${invoice.docNum} | Cont ${invoice.U_venda_futura}" +
                (notaAdicionalMemo?.let { " | $it" } ?: "")
            it.U_TX_DocEntryRef = invoice.docEntry
            it.paymentGroupCode = -1
            it.U_operacao_portal = operacaoPortal
            //TODO coloocar a referencia da nf de forma estruturada.
        }
    }

    internal fun verificarEntregaAutomatica(invoice: Invoice) {
        val nota = invoice.docEntry ?: throw Exception("Nota de entrega sem DocEntry")
        val rows = odbc.consultar(SqlResource.carregar("odbc/entrega-elegivel-conciliacao.sql"), mapOf("nota" to nota), 1).rows
        if (rows.size != 1 || rows.single()["Elegivel"].toString() != "1")
            throw Exception("Entrega NF ${invoice.docNum} cancelada, estornada, devolvida ou indisponível; apropriação automática não feita")
    }

    fun apropriacoesAtivas(invoice: Invoice): List<ApropriacaoAtiva> {
        val nota = invoice.docEntry ?: throw Exception("Nota de entrega sem DocEntry")
        return odbc.consultar(SqlResource.carregar("odbc/apropriacao-entrega-ativa.sql"), mapOf("nota" to nota), 100).rows.map {
            ApropriacaoAtiva(it["DocEntry"].toString(), it["DocNum"].toString(), it["Apropriado"].toString().toBigDecimal())
        }
    }
}

/** Apropriacao de adiantamento nao cancelada que aponta para uma nota de entrega (U_TX_DocEntryRef). */
data class ApropriacaoAtiva(val DocEntry: String, val DocNum: String, val Apropriado: BigDecimal)

/** A entrega ja tem apropriacao ativa: apropriar de novo consumiria o adiantamento do cliente em dobro. */
class EntregaJaApropriadaException(mensagem: String) : Exception(mensagem)
