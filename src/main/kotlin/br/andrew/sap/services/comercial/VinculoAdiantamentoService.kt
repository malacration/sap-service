package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.self.vendafutura.VinculoAdiantamentoLog
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.security.liberacao.Solicitante
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class PedidoVinculoAdiantamento(
    val novoDocEntry: Int? = null,
    val substituirDocEntries: List<Int> = emptyList(),
    val valorConferido: BigDecimal? = null,
)

data class AdiantamentoDoContrato(
    val docEntry: Int,
    val docNum: Int,
    val vencimento: String,
    val valor: BigDecimal,
    val classe: ClasseAdiantamento,
    val valorConsiderado: BigDecimal,
    val substituivel: Boolean,
    val motivos: List<String>,
    val boletos: List<StatusBoletoAdiantamento>,
)

data class CandidatoVinculoPrevia(
    val docEntry: Int,
    val docNum: Int,
    val data: String,
    val valor: BigDecimal,
    val contratoAtual: Int?,
    val elegivel: Boolean,
    val motivos: List<String>,
    val diferenca: BigDecimal,
    val aviso: String?,
)

data class PreviaVinculoAdiantamento(
    val contrato: Int,
    val statusContrato: String,
    val total: BigDecimal,
    val saldoAtual: BigDecimal,
    val saldoNecessario: BigDecimal,
    val tolerancia: BigDecimal,
    val substituir: List<Int>,
    val adiantamentos: List<AdiantamentoDoContrato>,
    val candidatos: List<CandidatoVinculoPrevia>,
    val erros: List<String>,
)

/**
 * Link a paid, unused advance (ODPI) to a future-sale contract and, optionally, return (ORIN in the
 * "Cancelado" sequence + unlink) open advances of the same contract that it replaces.
 *
 * Every rule is evaluated on fresh SAP reads: the preview is informational, and the worker repeats
 * the whole evaluation under the contract lock immediately before the single atomic changeset.
 */
@Service
class VinculoAdiantamentoService(
    private val contratos: ContratoVendaFuturaService,
    private val classificacao: AdiantamentoContratoService,
    private val candidatos: CandidatosVinculoAdiantamentoService,
    private val boletos: StatusBoletoAdiantamentoService,
    private val downPayments: DownPaymentService,
    private val creditNotes: CreditNotesService,
    private val factory: VinculoAdiantamentoBatchFactory,
    private val logs: VinculoAdiantamentoLogService,
    private val batch: BatchService,
    private val sql: SqlQueriesService,
    private val trava: TravaContratoVendaFutura,
    private val pix: ConferenciaPixAdiantamento,
    @Value("\${venda-futura.conta-controle:}") private val contaControle: String,
    @Value("\${venda-futura.vinculo-adiantamento.tolerancia:0.10}") private val tolerancia: BigDecimal,
    @Value("\${venda-futura.spread-maximo:1.00}") private val spreadMaximo: BigDecimal,
    @Value("\${venda-futura.vinculo-adiantamento.tipo-fallback-lancamento:true}") private val fallbackLancamento: Boolean,
) {
    private val logger = LoggerFactory.getLogger(VinculoAdiantamentoService::class.java)
    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    init {
        require(tolerancia >= BigDecimal.ZERO && tolerancia <= spreadMaximo) {
            "venda-futura.vinculo-adiantamento.tolerancia deve ficar entre 0 e venda-futura.spread-maximo"
        }
    }

    /**
     * Synchronous: one SL GET + one BankPlus check per open advance and one SL GET per eligible
     * candidate. The timing log is for the HMG measurement against the ~1.6 s proxy limit; if it is
     * exceeded, the preview moves into an asynchronous operation like the link itself.
     */
    fun previa(idContrato: Int, substituir: List<Int>): PreviaVinculoAdiantamento {
        val inicio = System.nanoTime()
        val previa = avaliar(idContrato, substituir.distinct(), novo = null).previa
        val ms = (System.nanoTime() - inicio) / 1_000_000
        if (ms > LIMITE_PROXY_MS)
            logger.warn("Previa de vinculo do contrato {} levou {} ms ({} adiantamentos, {} candidatos): acima do limite do proxy",
                idContrato, ms, previa.adiantamentos.size, previa.candidatos.size)
        else
            logger.info("Previa de vinculo do contrato {} levou {} ms ({} adiantamentos, {} candidatos)",
                idContrato, ms, previa.adiantamentos.size, previa.candidatos.size)
        return previa
    }

    /** Worker body: lock -> fresh revalidation -> idempotency -> one changeset -> documents. */
    fun executar(idContrato: Int, pedido: PedidoVinculoAdiantamento, solicitante: Solicitante): List<DocumentoGerado> {
        val novo = requireNotNull(pedido.novoDocEntry) { "Informe o adiantamento novo" }
        val selecionados = pedido.substituirDocEntries
        require(selecionados.toSet().size == selecionados.size) { "Adiantamento a substituir repetido" }
        require(novo !in selecionados) { "O adiantamento novo nao pode ser substituido por ele mesmo" }
        // The contract lock alone is not enough: two contracts of the same customer can both see the same
        // free advance. The advance locks (new + replaced) serialize them; SAP is re-read under both.
        return trava.executar(idContrato) { verificarContrato -> trava.executarAdiantamentos(listOf(novo) + selecionados) { verificarAdiantamentos ->
            val snapshots = candidatos.consultar(idContrato).associateBy { it.docEntry }
            val novoSnapshot = snapshots[novo]
                ?: throw IllegalStateException("O adiantamento DocEntry $novo nao e do cliente e da filial do contrato")
            val anteriores = selecionados.map { entry ->
                val s = snapshots[entry] ?: throw IllegalStateException("O adiantamento DocEntry $entry nao e do cliente e da filial do contrato")
                EstadoAdiantamentoAnterior(entry, s.contratoAtual, s.devolvido)
            }
            val estado = estadoVinculoAdiantamento(idContrato, novoSnapshot.contratoAtual, selecionados.toSet(), anteriores)
            if (estado == EstadoVinculoAdiantamento.CONCLUIDO) {
                logger.info("Vinculo do adiantamento {} ao contrato {} ja estava concluido", novo, idContrato)
                // a tentativa anterior pode ter gravado no SAP sem chegar aqui: o Code fixo evita a linha dupla
                return@executarAdiantamentos documentosGerados(novoSnapshot, selecionados)
                    .also { registrarEvento(idContrato, novoSnapshot, selecionados, it, null) }
            }
            val avaliacao = avaliar(idContrato, selecionados, novo, snapshots)
            val previa = avaliacao.previa
            val candidato = previa.candidatos.firstOrNull { it.docEntry == novo }
                ?: throw IllegalStateException("O adiantamento DocEntry $novo nao pode ser vinculado a este contrato")
            val erros = previa.erros + if (candidato.elegivel) emptyList() else candidato.motivos
            if (erros.isNotEmpty()) throw IllegalStateException(erros.joinToString("; "))
            if (estado != EstadoVinculoAdiantamento.NAO_INICIADO)
                throw IllegalStateException("Os adiantamentos estao num estado parcial (alterados fora do portal); confira no SAP antes de continuar")
            val conferido = requireNotNull(pedido.valorConferido) { "Informe o valor conferido na previa" }
            if (conferido.compareTo(previa.saldoNecessario) != 0)
                throw IllegalStateException("O saldo do contrato mudou desde a previa (R$ ${previa.saldoNecessario}); atualize a previa e confirme de novo")
            val novoDocumento = requireNotNull(avaliacao.documentoNovo) { "Adiantamento novo nao lido" }
            val antigos = selecionados.map { avaliacao.documentosAntigos[it] ?: error("Adiantamento $it nao lido") }
            val agora = LocalDateTime.now()
            val log = VinculoAdiantamentoLog(
                Code = codigoAuditoriaAdiantamento("VA", idContrato, novo, agora), U_Contrato = idContrato,
                U_Tipo = if (antigos.isEmpty()) "VINCULO" else "SUBSTITUICAO",
                U_NovoEntry = novo, U_NovoNum = null, U_NovoValor = null, U_Antigos = "[]",
                U_Saldo = previa.saldoNecessario, U_Diferenca = candidato.diferenca,
                U_Usuario = solicitante.nome.take(100), U_UsuarioId = solicitante.id.take(100),
                U_Data = agora.toLocalDate().toString(), U_Hora = agora.format(DateTimeFormatter.ofPattern("HH:mm")))
            val lote = factory.montar(idContrato, novoDocumento, antigos, log)
            // Expiry is not enough for an advance that is about to be returned: check its PIX at the bank.
            antigos.forEach { pix.conferir(it) }
            conferirVinculoAtual(novo, null)
            selecionados.forEach { conferirVinculoAtual(it, idContrato) }
            verificarContrato()
            verificarAdiantamentos()
            batch.run(lote)
            val documentos = documentosGerados(novoSnapshot, selecionados)
            registrarDevolucoes(log.Code, documentos)
            registrarEvento(idContrato, novoSnapshot, selecionados, documentos, previa.saldoNecessario)
            documentos
        } }
    }

    private fun registrarEvento(idContrato: Int, novo: SnapshotCandidatoVinculo, substituidos: List<Int>,
                                documentos: List<DocumentoGerado>, saldo: BigDecimal?) {
        val devolucoes = documentos.filter { it.tipo == "DEVOLUCAO" }.map { it.docNum ?: it.docEntry }
        val detalhe = listOfNotNull(
            substituidos.takeIf { it.isNotEmpty() }?.let { "Substitui os adiantamentos (DocEntry) ${it.joinToString()}" },
            devolucoes.takeIf { it.isNotEmpty() }?.let { "devolucoes ${it.joinToString()}" },
            saldo?.let { "saldo necessario R$ $it" },
        ).joinToString("; ")
        historico?.registrar(idContrato,
            if (substituidos.isEmpty()) TipoEventoContrato.ADIANTAMENTO_VINCULADO else TipoEventoContrato.ADIANTAMENTO_SUBSTITUIDO,
            DocumentoEvento("ODPI", novo.docEntry, novo.docNum), valor = novo.total, detalhe = detalhe)
    }

    /** Last read of U_venda_futura, under the locks and right before the changeset. */
    private fun conferirVinculoAtual(docEntry: Int, esperado: Int?) {
        val documento = downPayments.getById(docEntry).tryGetValue<DownPayment>()
        val atual = documento.U_venda_futura
        if (atual != esperado)
            throw IllegalStateException(if (atual == null) "O adiantamento Nº ${documento.docNum} nao esta mais vinculado ao contrato $esperado"
                else "O adiantamento Nº ${documento.docNum} foi vinculado ao contrato $atual por outra operacao; atualize a previa")
    }

    private class Avaliacao(
        val previa: PreviaVinculoAdiantamento,
        val documentoNovo: Document?,
        val documentosAntigos: Map<Int, DownPayment>,
    )

    private fun avaliar(
        idContrato: Int,
        substituir: List<Int>,
        novo: Int?,
        snapshotsLidos: Map<Int, SnapshotCandidatoVinculo>? = null,
    ): Avaliacao {
        if (contaControle.isBlank()) throw IllegalStateException("Configuracao venda-futura.conta-controle ausente neste ambiente")
        val contrato = contratos.getById(idContrato).tryGetValue<Contrato>()
        val linhas = classificacao.classificar(idContrato)
        val snapshots = snapshotsLidos ?: candidatos.consultar(idContrato).associateBy { it.docEntry }
        val erros = mutableListOf<String>()
        val contratoPermitido = contrato.U_status == Status.aberto || contrato.U_status == Status.entregue
        if (!contratoPermitido) erros += "Contrato ${contrato.U_status}: vinculo permitido apenas em contrato aberto ou entregue"

        val documentosAntigos = mutableMapOf<Int, DownPayment>()
        val adiantamentos = linhas.map { linha ->
            val motivos = mutableListOf<String>()
            var status = emptyList<StatusBoletoAdiantamento>()
            if (linha.classe() != ClasseAdiantamento.ABERTO) motivos += motivoClasse(linha)
            else {
                val snapshot = snapshots[linha.DocEntry]
                if (snapshot == null) motivos += "Adiantamento nao encontrado no cliente e filial do contrato"
                else {
                    val (verificado, lidos) = try { true to boletos.consultar(linha.DocEntry, snapshot.filial) } catch (e: Exception) {
                        logger.warn("BankPlus indisponivel para o adiantamento {}", linha.DocEntry, e)
                        false to emptyList()
                    }
                    status = lidos
                    val documento = try { downPayments.getById(linha.DocEntry).tryGetValue<DownPayment>() } catch (e: Exception) { null }
                    if (documento != null) documentosAntigos[linha.DocEntry] = documento
                    motivos += avaliarAdiantamentoParaSubstituir(AdiantamentoParaSubstituir(
                        cancelado = snapshot.cancelado, devolvido = snapshot.devolvido, aberto = snapshot.aberto,
                        pago = snapshot.pago, pagoCabecalho = snapshot.pagoCabecalho, pagoParcelas = snapshot.pagoParcelas,
                        parcelasVerificadas = snapshot.parcelas > 0 && snapshot.parcelasInvalidas == 0,
                        apropriado = snapshot.apropriado, conciliado = snapshot.conciliacoes > 0,
                        bankplusVerificado = verificado, boletosStatus = lidos.map { it.status },
                        pixValido = documento == null || temPixPotencialmenteValido(documento.documentInstallments.orEmpty()),
                    )).map { traduzirMotivoSubstituicao(it, lidos) }
                    if (documento == null) motivos += "Nao foi possivel ler o adiantamento no SAP"
                }
            }
            AdiantamentoDoContrato(linha.DocEntry, linha.DocNum, linha.vencimento().toString(), linha.DocTotal, linha.classe(),
                linha.valorConsiderado(), motivos.isEmpty(), motivos.distinct(), status)
        }
        val porEntry = adiantamentos.associateBy { it.docEntry }
        substituir.forEach { entry ->
            val a = porEntry[entry]
            when {
                a == null -> erros += "O adiantamento DocEntry $entry nao pertence a este contrato"
                !a.substituivel -> erros += "O adiantamento Nº ${a.docNum} (DocEntry $entry) nao pode ser substituido: ${a.motivos.joinToString("; ")}"
            }
        }
        val saldoAtual = contrato.total() - linhas.sumOf { it.valorConsiderado() }
        val saldoNecessario = contrato.total() - linhas.filter { it.DocEntry !in substituir }.sumOf { it.valorConsiderado() }
        if (saldoNecessario <= BigDecimal("0.01")) erros += "O contrato nao possui saldo a cobrir"

        val contexto = ContextoVinculo(idContrato, contrato.U_cardCode, contrato.U_filial, contaControle,
            saldoNecessario, contratoPermitido, tolerancia, spreadMaximo)
        var documentoNovo: Document? = null
        val lista = snapshots.values
            .filter { it.contratoAtual != idContrato && (novo == null || it.docEntry == novo) }
            .map { snapshot ->
                var elegibilidade = avaliarCandidatoVinculo(snapshot.candidato(true), contexto)
                if (elegibilidade.elegivel) {
                    val odata = try { downPayments.getById(snapshot.docEntry) } catch (e: Exception) { null }
                    val fatura = odata != null && adiantamentoEhFatura(odata, snapshot.evidenciaFatura(), fallbackLancamento)
                    elegibilidade = avaliarCandidatoVinculo(snapshot.candidato(fatura), contexto)
                    if (odata != null && snapshot.docEntry == novo) documentoNovo = odata.tryGetValue<Document>()
                }
                candidatoPrevia(snapshot, elegibilidade)
            }
            .sortedWith(compareByDescending<CandidatoVinculoPrevia> { it.elegivel }.thenByDescending { it.data })
        val previa = PreviaVinculoAdiantamento(idContrato, contrato.U_status.name, contrato.total(), saldoAtual,
            saldoNecessario, tolerancia, substituir, adiantamentos, lista, erros)
        return Avaliacao(previa, documentoNovo, documentosAntigos.filterKeys { it in substituir })
    }

    private fun candidatoPrevia(s: SnapshotCandidatoVinculo, e: ElegibilidadeVinculo): CandidatoVinculoPrevia {
        val motivos = e.motivos.map {
            when (it) {
                "Valor diferente do saldo permitido" ->
                    "O adiantamento Nº ${s.docNum} (DocEntry ${s.docEntry}) tem valor diferente do necessario " +
                        "(diferenca R$ ${e.diferenca.setScale(2, RoundingMode.HALF_UP)}). Solicite ao financeiro o cancelamento " +
                        "desse adiantamento para reaproveitar o pagamento neste contrato."
                "Adiantamento vinculado a outro contrato" -> "Vinculado ao contrato DocEntry ${s.contratoAtual}"
                "Tipo ou situacao invalida" -> "Nao e uma fatura de adiantamento valida (cancelada ou sem lancamento contabil)"
                "Adiantamento nao quitado" -> "Nao pago (R$ ${s.pago} de R$ ${s.total})"
                "Adiantamento ja utilizado" -> if (s.apropriado > BigDecimal.ZERO) "Ja apropriado em nota (R$ ${s.apropriado})" else "Ja conciliado com outro documento"
                else -> it
            }
        }
        val aviso = if (e.elegivel && e.diferenca > BigDecimal.ZERO)
            "Faltam R$ ${e.diferenca.setScale(2, RoundingMode.HALF_UP)}; a diferenca sera fechada na baixa com spread da ultima entrega"
        else null
        return CandidatoVinculoPrevia(s.docEntry, s.docNum, s.data, s.total, s.contratoAtual, e.elegivel, motivos, e.diferenca, aviso)
    }

    private fun motivoClasse(linha: AdiantamentoContrato): String = when (linha.classe()) {
        ClasseAdiantamento.CANCELADO -> "Cancelado: ja nao conta no saldo"
        ClasseAdiantamento.DEVOLVIDO -> "Devolvido: conta so o que foi pago"
        ClasseAdiantamento.PAGO -> "Ja recebeu R$ ${linha.Pago}"
        ClasseAdiantamento.PARCIAL -> "Ja recebeu R$ ${linha.Pago}"
        ClasseAdiantamento.APROPRIADO -> "Usado em nota (R$ ${linha.Apropriado})"
        ClasseAdiantamento.ABERTO -> "Aberto"
    }

    private fun traduzirMotivoSubstituicao(motivo: String, lidos: List<StatusBoletoAdiantamento>): String =
        if (motivo.startsWith("Boleto bancario")) {
            val ativos = lidos.filter { it.status?.trim()?.equals("Cancelado", true) != true }
            if (ativos.isEmpty()) "Nao foi possivel consultar o boleto no banco"
            else "Boleto ativo no banco (" + ativos.joinToString { "${it.status ?: "status desconhecido"}, nosso numero ${it.nossoNumero ?: "-"}" } +
                "). Peca o cancelamento na cobranca e tente de novo."
        } else if (motivo == "PIX ainda valido") "PIX ainda valido; aguarde expirar"
        else motivo

    private fun documentosGerados(novo: SnapshotCandidatoVinculo, antigos: List<Int>): List<DocumentoGerado> =
        listOf(DocumentoGerado("ADIANTAMENTO_VINCULADO", novo.docEntry, novo.docNum)) + antigos.flatMap { antigo ->
            devolucoes(antigo).map { orin ->
                val docNum = try { creditNotes.getById(orin).tryGetValue<CreditNotes>().docNum?.toIntOrNull() } catch (e: Exception) { null }
                DocumentoGerado("DEVOLUCAO", orin, docNum)
            }
        }

    private fun devolucoes(adiantamento: Int): List<Int> =
        sql.execute("devolucao-adiantamento.sql", Parameter("docEntry", adiantamento))
            ?.tryGetValues<DocEntry>()?.mapNotNull { it.DocEntry } ?: emptyList()

    /** The changeset already holds the audit row; failing to add the ORIN numbers here undoes nothing. */
    private fun registrarDevolucoes(code: String, documentos: List<DocumentoGerado>) {
        val orins = documentos.filter { it.tipo == "DEVOLUCAO" }
        if (orins.isEmpty()) return
        try {
            logs.update(mapOf("U_Devolucoes" to OData().mapper.writeValueAsString(orins)), "'$code'")
        } catch (e: Exception) {
            logger.warn("Nao foi possivel registrar as devolucoes {} na auditoria {}", orins, code, e)
        }
    }

    companion object {
        private const val LIMITE_PROXY_MS = 1_500L
        fun operacao(contrato: Int, novo: Int) = "vinculo-$contrato-$novo"
    }
}
