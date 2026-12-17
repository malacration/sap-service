package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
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
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Pageable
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
    private val pix: ConferenciaPixAdiantamento,
    private val creditNotes: CreditNotesService,
    private val logs: VinculoAdiantamentoLogService,
    private val batch: BatchService,
    private val sql: SqlQueriesService,
    private val trava: TravaContratoVendaFutura,
) {
    private val logger = LoggerFactory.getLogger(DevolucaoAdiantamentoService::class.java)
    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    fun executar(contrato: Int, docEntry: Int, solicitante: Solicitante): List<DocumentoGerado> =
        trava.executar(contrato) { verificarContrato -> trava.executarAdiantamentos(listOf(docEntry)) { verificarAdiantamento ->
        val adiantamento = downPayments.getById(docEntry).tryGetValue<DownPayment>()
        val vinculo = adiantamento.U_venda_futura
        val devolucoes = devolucoes(docEntry)
        if (devolucoes.isNotEmpty()) {
            if (vinculo == null) {
                if (!pertenciaAoContrato(contrato, docEntry, devolucoes))
                    throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} ja foi devolvido, mas nao por este contrato")
                logger.info("Adiantamento {} do contrato {} ja estava devolvido", docEntry, contrato)
                return@executarAdiantamentos devolucoes.map { documento(it) }
                    .also { registrarEvento(contrato, adiantamento, it) }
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
        pix.conferir(adiantamento)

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
            Code = codigoAuditoriaAdiantamento("DA", contrato, docEntry, agora), U_Contrato = contrato, U_Tipo = "DEVOLUCAO",
            U_NovoEntry = null, U_NovoNum = null, U_NovoValor = null,
            U_Antigos = JacksonMappers.kotlin().writeValueAsString(listOf(mapOf("docEntry" to docEntry, "docNum" to adiantamento.docNum))),
            U_Saldo = BigDecimal(adiantamento.DocTotal ?: "0"), U_Diferenca = BigDecimal.ZERO,
            U_Usuario = solicitante.nome.take(100), U_UsuarioId = solicitante.id.take(100), U_Data = data, U_Hora = hora)
        val lote = BatchList()
            .add(BatchMethod.PATCH, DownPaymentUnsetVendaFutura(adiantamento), downPayments)
            .add(BatchMethod.POST, devolucao, creditNotes)
            .add(BatchMethod.POST, log, logs)
        val atual = downPayments.getById(docEntry).tryGetValue<DownPayment>().U_venda_futura
        if (atual != contrato)
            throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} mudou de contrato durante a operacao; atualize a tela")
        verificarContrato()
        verificarAdiantamento()
        batch.run(lote)
        val geradas = devolucoes(docEntry).map { documento(it) }
        if (geradas.isNotEmpty())
            try {
                logs.update(mapOf("U_Devolucoes" to JacksonMappers.kotlin().writeValueAsString(geradas)), "'${log.Code}'")
            } catch (e: Exception) {
                logger.warn("Nao foi possivel registrar a devolucao {} na auditoria {}", geradas, log.Code, e)
            }
        registrarEvento(contrato, adiantamento, geradas)
        geradas
    } }

    /** Code fixo pelo adiantamento: a nova tentativa (ja devolvido) nao duplica a linha. */
    private fun registrarEvento(contrato: Int, adiantamento: DownPayment, geradas: List<DocumentoGerado>) {
        historico?.registrar(contrato, TipoEventoContrato.ADIANTAMENTO_DEVOLVIDO,
            DocumentoEvento("ODPI", adiantamento.docEntry, adiantamento.docNum?.toIntOrNull()),
            valor = adiantamento.DocTotal?.toBigDecimalOrNull(),
            detalhe = geradas.takeIf { it.isNotEmpty() }?.let { "Devolucao (nota de credito) ${it.joinToString { d -> (d.docNum ?: d.docEntry).toString() }}" })
    }

    /**
     * Evidence for the already-returned retry: an audit row of this contract that lists the advance
     * (DEVOLUCAO or SUBSTITUICAO), or an ORIN whose comment names this contract. Without it the
     * advance was returned by another contract and this one must not report it as its own.
     */
    private fun pertenciaAoContrato(contrato: Int, docEntry: Int, devolucoes: List<Int>): Boolean {
        val auditoria = try {
            logs.get(Filter("U_Contrato", contrato, Condicao.EQUAL), Pageable.ofSize(1000)).tryGetValues<VinculoAdiantamentoLog>()
                .any { docEntry in entriesAntigos(it.U_Antigos) }
        } catch (e: Exception) {
            logger.warn("Nao foi possivel ler a auditoria do contrato {}", contrato, e)
            false
        }
        if (auditoria) return true
        val marca = Regex("\\bcontrato $contrato\\b")
        return devolucoes.any { orin ->
            try { creditNotes.getById(orin).tryGetValue<CreditNotes>().comments?.let { marca.containsMatchIn(it) } == true }
            catch (e: Exception) { false }
        }
    }

    private fun entriesAntigos(json: String?): List<Int> = try {
        JacksonMappers.kotlin().readTree(json ?: "[]").mapNotNull { it.get("docEntry")?.asInt() }
    } catch (e: Exception) { emptyList() }

    private fun devolucoes(docEntry: Int): List<Int> =
        sql.execute("devolucao-adiantamento.sql", Parameter("docEntry", docEntry))
            ?.tryGetValues<DocEntry>()?.mapNotNull { it.DocEntry } ?: emptyList()

    private fun documento(orin: Int): DocumentoGerado {
        val docNum = try { creditNotes.getById(orin).tryGetValue<CreditNotes>().docNum?.toIntOrNull() } catch (e: Exception) { null }
        return DocumentoGerado("DEVOLUCAO", orin, docNum)
    }

    companion object {
        fun operacao(contrato: Int, docEntry: Int) = "devolucao-$contrato-$docEntry"
    }
}
