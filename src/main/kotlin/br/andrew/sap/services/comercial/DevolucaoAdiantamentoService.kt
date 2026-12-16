package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import br.andrew.sap.model.self.vendafutura.VinculoAdiantamentoLog
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.security.liberacao.Solicitante
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * "Devolver" an open, unpaid advance of a contract: unlink it and post the ORIN (sequence
 * "Cancelado", SequenceCode 1) in one changeset, the same pattern the troca uses, plus the audit row.
 * It only returns the advance; issuing the balance again is the "gerar adiantamentos" button.
 *
 * Checked under the contract lock right before the write: it belongs to the contract, is open, has
 * nothing paid (receipts, header and installments), is not used, has no active BankPlus boleto
 * (anything not "Cancelado", or BankPlus unreachable, blocks) and no PIX that is valid or paid. A paid
 * PIX is settled through verificaPixEhBaixa and the advance is NOT returned.
 */
@Service
class DevolucaoAdiantamentoService(
    private val downPayments: DownPaymentService,
    private val candidatos: CandidatosVinculoAdiantamentoService,
    private val boletos: StatusBoletoAdiantamentoService,
    private val pix: PixPaymentVerificationService,
    private val creditNotes: CreditNotesService,
    private val logs: VinculoAdiantamentoLogService,
    private val batch: BatchService,
    private val sql: SqlQueriesService,
    private val trava: TravaContratoVendaFutura,
) {
    private val logger = LoggerFactory.getLogger(DevolucaoAdiantamentoService::class.java)

    fun executar(contrato: Int, docEntry: Int, solicitante: Solicitante): List<DocumentoGerado> = trava.executar(contrato) { verificar ->
        val adiantamento = downPayments.getById(docEntry).tryGetValue<DownPayment>()
        val vinculo = adiantamento.U_venda_futura
        val devolucoes = devolucoes(docEntry)
        if (devolucoes.isNotEmpty()) {
            if (vinculo == null) {
                logger.info("Adiantamento {} do contrato {} ja estava devolvido", docEntry, contrato)
                return@executar devolucoes.map { documento(it) }
            }
            throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} ja tem devolucao mas continua vinculado ao contrato $vinculo; confira no SAP")
        }
        if (vinculo != contrato) throw IllegalStateException("O adiantamento DocEntry $docEntry nao pertence ao contrato $contrato")

        val snapshot = candidatos.consultar(contrato).firstOrNull { it.docEntry == docEntry }
            ?: throw IllegalStateException("O adiantamento DocEntry $docEntry nao e do cliente e da filial do contrato")
        val (verificado, status) = try { true to boletos.consultar(docEntry, snapshot.filial) } catch (e: Exception) {
            logger.warn("BankPlus indisponivel para o adiantamento {}", docEntry, e)
            false to emptyList()
        }
        val motivos = avaliarAdiantamentoParaSubstituir(AdiantamentoParaSubstituir(
            cancelado = snapshot.cancelado, devolvido = snapshot.devolvido, aberto = snapshot.aberto,
            pago = snapshot.pago, pagoCabecalho = snapshot.pagoCabecalho, pagoParcelas = snapshot.pagoParcelas,
            parcelasVerificadas = snapshot.parcelas > 0 && snapshot.parcelasInvalidas == 0,
            apropriado = snapshot.apropriado, conciliado = snapshot.conciliacoes > 0,
            bankplusVerificado = verificado, boletosStatus = status.map { it.status },
            pixValido = false,
        )).map { motivo ->
            if (!motivo.startsWith("Boleto bancario")) motivo
            else if (!verificado) "Nao foi possivel consultar o boleto no banco"
            else "Boleto ativo no banco (" + status.filter { it.status?.trim()?.equals("Cancelado", true) != true }
                .joinToString { "${it.status ?: "status desconhecido"}, nosso numero ${it.nossoNumero ?: "-"}" } +
                "). Peca o cancelamento na cobranca e tente de novo."
        }
        if (motivos.isNotEmpty())
            throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} nao pode ser devolvido: ${motivos.joinToString("; ")}")
        conferirPix(adiantamento)

        val agora = LocalDateTime.now()
        val data = agora.toLocalDate().toString()
        val hora = agora.format(DateTimeFormatter.ofPattern("HH:mm"))
        val devolucao = downPayments.devolucaoAdiantamentoVendaFutura(adiantamento).also {
            it.U_TX_DocEntryRef = docEntry
            it.U_TX_DocTypeRef = 203
            it.SequenceCode = 1
            it.comments = "Adiantamento ${adiantamento.docNum} devolvido no portal por ${solicitante.nome} em $data $hora (contrato $contrato)"
            it.journalMemo = it.comments?.take(50)
        }
        val log = VinculoAdiantamentoLog(
            Code = codigo(contrato, docEntry), U_Contrato = contrato, U_Tipo = "DEVOLUCAO",
            U_NovoEntry = null, U_NovoNum = null, U_NovoValor = null,
            U_Antigos = JacksonMappers.kotlin().writeValueAsString(listOf(mapOf("docEntry" to docEntry, "docNum" to adiantamento.docNum))),
            U_Saldo = BigDecimal(adiantamento.DocTotal ?: "0"), U_Diferenca = BigDecimal.ZERO,
            U_Usuario = solicitante.nome.take(100), U_UsuarioId = solicitante.id.take(100), U_Data = data, U_Hora = hora)
        val lote = BatchList()
            .add(BatchMethod.PATCH, DownPaymentUnsetVendaFutura(adiantamento), downPayments)
            .add(BatchMethod.POST, devolucao, creditNotes)
            .add(BatchMethod.POST, log, logs)
        verificar()
        batch.run(lote)
        val geradas = devolucoes(docEntry).map { documento(it) }
        if (geradas.isNotEmpty())
            try {
                logs.update(mapOf("U_Devolucoes" to JacksonMappers.kotlin().writeValueAsString(geradas)), "'${log.Code}'")
            } catch (e: Exception) {
                logger.warn("Nao foi possivel registrar a devolucao {} na auditoria {}", geradas, log.Code, e)
            }
        geradas
    }

    /** Any PIX reference is checked at the bank: paid -> settled now and blocked; still valid -> blocked. */
    private fun conferirPix(adiantamento: DownPayment) {
        val comPix = adiantamento.documentInstallments.orEmpty().filter { !it.U_pix_reference.isNullOrBlank() }
        comPix.forEach { parcela ->
            val transacao = try { pix.verificaPixEhBaixa(adiantamento, parcela) } catch (e: Exception) {
                throw IllegalStateException("Nao foi possivel consultar o PIX do adiantamento Nº ${adiantamento.docNum}; tente de novo", e)
            }
            if (transacao.paid)
                throw IllegalStateException("O PIX do adiantamento Nº ${adiantamento.docNum} foi pago e acabou de ser baixado no SAP; " +
                    "o adiantamento nao foi devolvido")
        }
        if (temPixPotencialmenteValido(comPix))
            throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} tem PIX ainda valido; aguarde expirar")
    }

    private fun devolucoes(docEntry: Int): List<Int> =
        sql.execute("devolucao-adiantamento.sql", Parameter("docEntry", docEntry))
            ?.tryGetValues<DocEntry>()?.mapNotNull { it.DocEntry } ?: emptyList()

    private fun documento(orin: Int): DocumentoGerado {
        val docNum = try { creditNotes.getById(orin).tryGetValue<CreditNotes>().docNum?.toIntOrNull() } catch (e: Exception) { null }
        return DocumentoGerado("DEVOLUCAO", orin, docNum)
    }

    companion object {
        fun codigo(contrato: Int, docEntry: Int) = "DA$contrato-$docEntry".take(20)
        fun operacao(contrato: Int, docEntry: Int) = "devolucao-$contrato-$docEntry"
    }
}
