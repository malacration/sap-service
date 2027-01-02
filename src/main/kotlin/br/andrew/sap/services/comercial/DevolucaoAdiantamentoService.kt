package br.andrew.sap.services.comercial

import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import br.andrew.sap.model.self.vendafutura.Contrato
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
import java.time.format.DateTimeFormatter

/**
 * "Devolver" an open, unpaid advance of a contract: unlink it and post the ORIN (sequence
 * "Cancelado", SequenceCode 1) in one changeset, the same pattern the troca uses, plus the audit row.
 * It only returns the advance; issuing the balance again is the "gerar adiantamentos" button.
 *
 * Checked under the contract lock right before the write: it belongs to the contract, is open, has
 * nothing paid (receipts, header and installments), is not used, has no active BankPlus boleto
 * (anything not "Cancelado", or BankPlus unreachable, blocks) and no paid PIX. A valid unpaid one does not block. A paid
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

    /** Cancelado e concluido sem saldo sao so leitura. Nulo so nos testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired
    var saldo: SaldoContratoVendaFuturaService? = null

    @org.springframework.beans.factory.annotation.Autowired
    var contratos: ContratoVendaFuturaService? = null

    fun executar(contrato: Int, docEntry: Int, solicitante: Solicitante): List<DocumentoGerado> =
        trava.executar(contrato) { verificar ->
            val contratoAtivo = saldo?.let { servico ->
                contratos!!.getById(contrato).tryGetValue<Contrato>().also(servico::exigirNaoEncerrado)
            }
            devolverSobTrava(contrato, docEntry, solicitante, verificar, contratoAtivo)
        }

    /** For an operation that already holds the contract lock (it is not reentrant) for all of its steps. */
    fun executarSobTrava(contrato: Int, docEntry: Int, solicitante: Solicitante, verificarContrato: () -> Unit): List<DocumentoGerado> =
        devolverSobTrava(contrato, docEntry, solicitante, verificarContrato, null)

    private fun devolverSobTrava(contrato: Int, docEntry: Int, solicitante: Solicitante, verificarContrato: () -> Unit,
                                 contratoAtivo: Contrato?): List<DocumentoGerado> =
        trava.executarAdiantamentos(listOf(docEntry)) { verificarAdiantamento ->
        val adiantamento = downPayments.getById(docEntry).tryGetValue<DownPayment>()
        val vinculo = adiantamento.U_venda_futura
        val devolucoes = sql.devolucoesDoAdiantamento(docEntry)
        if (devolucoes.isNotEmpty()) {
            if (vinculo == null) {
                if (!pertenciaAoContrato(contrato, docEntry, devolucoes))
                    throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} já foi devolvido, mas não por este contrato")
                logger.info("Adiantamento {} do contrato {} ja estava devolvido", docEntry, contrato)
                return@executarAdiantamentos devolucoes.map { creditNotes.documentoDevolucao(it) }
                    .also { registrarEvento(contrato, adiantamento, it) }
            }
            throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} já tem devolução mas continua vinculado ao contrato $vinculo; confira no SAP")
        }
        conferirElegivel(contrato, docEntry, adiantamento)

        val agora = CarimboPortal.agora()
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
            throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} mudou de contrato durante a operação; atualize a tela")
        verificarContrato()
        verificarAdiantamento()
        contratoAtivo?.let { saldo?.reabrirSeNecessario(it, verificarContrato) }
        batch.run(lote)
        val geradas = try { sql.devolucoesDoAdiantamento(docEntry).map { creditNotes.documentoDevolucao(it) } } catch (e: Exception) {
            throw OperacaoIncertaException("O adiantamento Nº ${adiantamento.docNum} foi devolvido no SAP, mas não foi possível ler a " +
                "devolução gerada (${e.message}). Atualize a tela antes de repetir.", e)
        }
        if (geradas.isNotEmpty())
            try {
                logs.update(mapOf("U_Devolucoes" to JacksonMappers.kotlin().writeValueAsString(geradas)), "'${log.Code}'")
            } catch (e: Exception) {
                logger.warn("Nao foi possivel registrar a devolucao {} na auditoria {}", geradas, log.Code, e)
            }
        registrarEvento(contrato, adiantamento, geradas)
        geradas
    }

    /**
     * Everything that would refuse the return, without writing the return. An operation that returns several
     * advances calls it for all of them before the first write. (A paid PIX is settled here, and it refuses.)
     */
    fun conferir(contrato: Int, docEntry: Int) =
        conferirElegivel(contrato, docEntry, downPayments.getById(docEntry).tryGetValue<DownPayment>())

    /** For previews: why the bank blocks the return; empty = every boleto is "Cancelado" (or there is none). */
    fun bloqueiosDoBanco(adiantamentos: List<AdiantamentoContrato>, filial: Int): List<String> {
        fun semConsulta(a: AdiantamentoContrato, e: Throwable) =
            listOf("Adiantamento Nº ${a.DocNum}: não foi possível consultar o boleto no BankPlus (${e.message})")
        val lidos = try { boletos.consultarVarios(adiantamentos.map { it.DocEntry }, filial) }
            catch (e: Exception) { return adiantamentos.flatMap { semConsulta(it, e) } }
        return adiantamentos.flatMap { a ->
            lidos.getValue(a.DocEntry).fold({ status ->
                status.ativos().map { "Adiantamento Nº ${a.DocNum}: boleto ativo no banco (${it.status ?: "status desconhecido"}, " +
                    "nosso número ${it.nossoNumero ?: "-"}). Peça o cancelamento na cobrança e tente novamente." }
            }, { semConsulta(a, it) })
        }
    }

    private fun conferirElegivel(contrato: Int, docEntry: Int, adiantamento: DownPayment) {
        if (adiantamento.U_venda_futura != contrato)
            throw IllegalStateException("O adiantamento DocEntry $docEntry não pertence ao contrato $contrato")
        val snapshot = candidatos.consultar(contrato).firstOrNull { it.docEntry == docEntry }
            ?: throw IllegalStateException("O adiantamento DocEntry $docEntry não é do cliente e da filial do contrato")
        val motivos = motivosParaNaoDevolver(snapshot, boletos.consultarOuNulo(docEntry, snapshot.filial, logger))
        if (motivos.isNotEmpty())
            throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} não pode ser devolvido: ${motivos.joinToString("; ")}")
        pix.conferir(adiantamento)
    }

    /** Code fixo pelo adiantamento: a nova tentativa (ja devolvido) nao duplica a linha. */
    private fun registrarEvento(contrato: Int, adiantamento: DownPayment, geradas: List<DocumentoGerado>) {
        historico?.registrar(contrato, TipoEventoContrato.ADIANTAMENTO_DEVOLVIDO,
            DocumentoEvento("ODPI", adiantamento.docEntry, adiantamento.docNum?.toIntOrNull()),
            valor = adiantamento.DocTotal?.toBigDecimalOrNull(),
            detalhe = geradas.takeIf { it.isNotEmpty() }?.let { "Devolução (nota de crédito) ${it.joinToString { d -> (d.docNum ?: d.docEntry).toString() }}" })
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

    companion object {
        fun operacao(contrato: Int, docEntry: Int) = "devolucao-$contrato-$docEntry"
    }
}
