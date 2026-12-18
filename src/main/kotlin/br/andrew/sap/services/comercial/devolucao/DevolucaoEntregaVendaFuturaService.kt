package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.rastreio.HistoricoContratoService
import JournalEntry
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.exceptions.SapGenericException
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal
import java.math.RoundingMode

data class LinhaDevolucaoEntrega(
    val linha: Int,
    val item: String,
    val descricao: String?,
    val unidade: String?,
    val entregue: BigDecimal,
    val devolvido: BigDecimal,
    val disponivel: BigDecimal,
    val precoUnitario: BigDecimal,
    val lotes: Int,
)

data class PreviaDevolucaoEntrega(
    val contrato: Int,
    val nota: Int,
    val notaNum: String?,
    val cliente: String,
    val clienteNome: String?,
    val filial: String,
    val totalNota: BigDecimal,
    val linhas: List<LinhaDevolucaoEntrega>,
    val bloqueios: List<String>,
)

data class LinhaPedidoDevolucao(val linha: Int = -1, val quantidade: BigDecimal = BigDecimal.ZERO)

/** Corpo do POST. [chave] e gerada pela tela a cada confirmacao (idempotencia do reenvio). */
data class PedidoDevolucaoEntrega(val chave: String = "", val linhas: List<LinhaPedidoDevolucao> = listOf()) {
    /** Linhas com quantidade, ordenadas: dois corpos com o mesmo conteudo tem a mesma assinatura. */
    fun assinatura(): String = linhas.filter { it.quantidade.signum() > 0 }.sortedBy { it.linha }
        .joinToString(";") { "${it.linha}=${it.quantidade.stripTrailingZeros().toPlainString()}" }
}

/** Devolucao fiscal (ORIN) copiada da nota; os UDFs extras so existem neste payload. */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class DevolucaoEntregaPayload(cardCode: String, linhas: List<DocumentLines>, filial: String) :
    CreditNotes(cardCode, null, linhas, filial) {
    // o portal faz o VFDV e a conciliacao; com 1 o schedule estorno() faria o VFDV de novo
    @JsonProperty("U_conciliar_automatico")
    var U_conciliar_automatico: String = "0"
    // correlacao da operacao: a nova tentativa acha a devolucao ja gravada em vez de duplicar
    @JsonProperty("U_operacao_portal")
    var U_operacao_portal: String? = null
}

/**
 * Devolucao de nota de entrega de venda futura NAO apropriada pelo portal (ClickUp 17tvzmuyvat).
 *
 * Passos (dentro da trava do contrato): reabre a nota cancelando SO a conciliacao nota x VFET, emite a
 * devolucao copiada da nota (BaseType 13 / BaseEntry / BaseLine), garante nota x devolucao conciliadas,
 * lanca o VFDV (EstornoReclassificacaoVendaFuturaService) e concilia nota + VFDVs x VFET pelos saldos
 * em aberto (ConciliacaoDevolucaoEntrega). Entrega apropriada (VFEC) fica no processo manual.
 *
 * Se o SAP recusar a devolucao, a conciliacao e as marcas da nota voltam como estavam. Depois da
 * devolucao emitida nada e desfeito: a nova tentativa acha a devolucao por U_operacao_portal e segue
 * do passo seguinte.
 */
@Service
class DevolucaoEntregaVendaFuturaService(
    private val invoiceService: InvoiceService,
    private val creditNotesService: CreditNotesService,
    private val reconciliacoes: InternalReconciliationsService,
    private val estornoService: EstornoReclassificacaoVendaFuturaService,
    private val conciliacao: ConciliacaoDevolucaoEntregaService,
    private val trava: TravaContratoVendaFutura,
    private val odbc: OdbcClient,
) {
    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    /** Reabre o contrato entregue/concluido na hora; opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var statusContrato: br.andrew.sap.services.comercial.StatusContratoVendaFuturaService? = null

    private val logger = LoggerFactory.getLogger(DevolucaoEntregaVendaFuturaService::class.java)

    companion object {
        const val PAPEL = "vf_devolucao_entrega"
        private val TIPOS_CONCILIACAO_ACEITOS = setOf(DocumentTypes.oJournalEntries.value, DocumentTypes.oCreditNotes.value)

        fun podeEmitir(auth: Any?): Boolean = auth is User && ("admin" in auth.roles || PAPEL in auth.roles)
    }

    /**
     * Fluxo antigo (botao "Devolver" + devolucao feita no SAP): reabre a nota cancelando so a
     * conciliacao que tem a nota E o VFET exato. Antes exigia uma unica conciliacao na nota, e na
     * segunda devolucao a conciliacao nota x primeira devolucao travava (ou seria cancelada).
     */
    fun liberarParaDevolucao(docEntry: Int, usuario: User): List<RecomNum> {
        val nota = invoiceService.getById(docEntry).tryGetValue<Invoice>()
        exigirFilial(nota, usuario)
        if (estornoService.apropriacoes(listOf(docEntry)).isNotEmpty())
            throw EntregaApropriadaException("A entrega NF ${nota.docNum} ja teve o adiantamento apropriado; a devolucao e feita manualmente no SAP")
        val vfet = conciliacao.vfetAtivo(nota)
        val alvo = reconciliacoes.reconciliacaoEntre(docEntry, DocumentTypes.oInvoices.value, vfet, DocumentTypes.oJournalEntries.value)
        if (alvo.isEmpty())
            throw IllegalStateException("Nao existe conciliacao entre a nota e a reclassificacao, proceda com a devolucao no SAP! [$docEntry]")
        if (alvo.size > 1)
            throw IllegalStateException("Mais de uma conciliacao entre a nota e a reclassificacao; resolva no SAP [$docEntry]")
        invoiceService.update("{ \"U_conciliar_automatico\" : \"0\", \"U_vf_estornada\" : \"1\"}", docEntry.toString())
        cancelar(alvo.single())
        historico?.registrar(nota.U_venda_futura, TipoEventoContrato.CONCILIACAO_CANCELADA,
            DocumentoEvento("OINV", nota.docEntry, nota.docNum?.toIntOrNull()),
            detalhe = "Conciliacao ${alvo.single().ReconNum} da NF ${nota.docNum} com a reclassificacao $vfet cancelada para a devolucao no SAP",
            chave = "CONCILIACAO_CANCELADA-${alvo.single().ReconNum}")
        return alvo
    }

    private fun exigirFilial(nota: Invoice, usuario: User): String {
        val filial = nota.getBPL_IDAssignedToInvoice()
        if ("admin" !in usuario.roles && filial.toIntOrNull() !in usuario.bussinesPlace)
            throw IllegalArgumentException("Voce nao tem acesso a filial $filial da nota ${nota.docNum}")
        return filial
    }

    fun previa(contrato: Int, docEntry: Int, usuario: User): PreviaDevolucaoEntrega =
        avaliar(contrato, invoiceService.getById(docEntry).tryGetValue<Invoice>(), usuario)

    /**
     * [naOperacao]: chamado pelo job ([executar]) sob a trava do contrato. Ai a nota reaberta sem conciliacao
     * com o VFET nao bloqueia: e o estado que um POST sem resposta (que nao gravou a ORIN) deixa, e a nova
     * tentativa da mesma operacao precisa passar. O conciliar final, sob a mesma trava, ainda exige que nota,
     * VFDV e VFET fechem no centavo. ORIN do portal sem VFDV continua bloqueando.
     */
    private fun avaliar(contrato: Int, nota: Invoice, usuario: User, naOperacao: Boolean = false): PreviaDevolucaoEntrega {
        if (nota.U_venda_futura != contrato)
            throw IllegalArgumentException("A nota ${nota.docNum} nao pertence ao contrato $contrato")
        val filial = exigirFilial(nota, usuario)

        val bloqueios = mutableListOf<String>()
        if (nota.U_entrega_vf != 1) bloqueios += "A nota nao e uma entrega de venda futura"
        if (nota.Cancelled == Cancelled.tYES) bloqueios += "A nota esta cancelada"
        if (estornoService.apropriacoes(listOf(nota.docEntry!!)).isNotEmpty())
            bloqueios += "A entrega ja teve o adiantamento apropriado: a devolucao e feita manualmente no SAP"
        else try {
            val vfet = conciliacao.vfetAtivo(nota)
            bloqueios += pendencias(nota, vfet, naOperacao)
        } catch (e: IllegalStateException) {
            bloqueios += e.message ?: "Reclassificacao da entrega nao encontrada"
        }
        val outros = reconciliacoes.contrapartidasReconciliacao(nota.docEntry!!, DocumentTypes.oInvoices.value)
            .filter { it !in TIPOS_CONCILIACAO_ACEITOS }.distinct()
        if (outros.isNotEmpty())
            bloqueios += "A nota tem conciliacoes nao esperadas (tipos ${outros.joinToString()}), por exemplo pagamento; resolva no SAP"

        val devolvido = quantidadesDevolvidas(nota.docEntry!!)
        val linhas = nota.DocumentLines.filter { it.ItemCode != null && it.LineNum != null }.map { l ->
            val entregue = BigDecimal(l.Quantity.replace(',', '.'))
            val ja = devolvido[l.LineNum!!] ?: BigDecimal.ZERO
            val preco = if (entregue.signum() > 0 && l.LineTotal != null)
                BigDecimal.valueOf(l.LineTotal!!).divide(entregue, 6, RoundingMode.HALF_UP) else BigDecimal.ZERO
            LinhaDevolucaoEntrega(l.LineNum!!, l.ItemCode!!, l.ItemDescription, l.MeasureUnit ?: l.SalUnitMsr,
                entregue, ja, (entregue - ja).max(BigDecimal.ZERO), preco, l.BatchNumbers.size)
        }
        if (linhas.none { it.disponivel.signum() > 0 })
            bloqueios += "Toda a quantidade da nota ja foi devolvida"

        return PreviaDevolucaoEntrega(contrato, nota.docEntry!!, nota.docNum, nota.CardCode, nota.cardName, filial,
            BigDecimal(nota.DocTotal ?: "0"), linhas, bloqueios)
    }

    /**
     * Uma operacao anterior que parou depois de reabrir a nota ou de gravar a ORIN tem que terminar antes
     * de outra devolucao da mesma nota: ORIN do portal sem VFDV, ou nota/VFDV/VFET com saldo em aberto
     * (a nota nao esta conciliada com a reclassificacao). Falha na consulta tambem bloqueia.
     */
    private fun pendencias(nota: Invoice, vfet: Int, naOperacao: Boolean): List<String> = try {
        val semEstorno = conciliacao.devolucoesSemEstorno(nota.docEntry!!)
        val abertas = if (naOperacao) emptyList() else conciliacao.partidas(nota.docEntry!!, vfet)
        semEstorno.map {
            "A devolucao Nº ${it.docNum ?: it.docEntry} desta nota ainda nao terminou (sem o estorno VFDV). Repita a operacao " +
                "pendente com a mesma confirmacao${it.operacao?.let { op -> " ($op)" } ?: ""} ou procure o financeiro antes de outra devolucao"
        } + if (abertas.isEmpty() || semEstorno.isNotEmpty()) emptyList() else listOf(
            "A nota esta reaberta sem conciliacao com a reclassificacao (VFET) - recuperacao pendente de uma operacao anterior " +
                "(${abertas.joinToString { "${it.origem} ${it.transId}" }}). Repita a operacao pendente ou procure o financeiro")
    } catch (e: Exception) {
        logger.warn("Nao foi possivel conferir pendencias de devolucao da nota {}", nota.docNum, e)
        listOf("Nao foi possivel conferir se ha devolucao pendente desta nota; tente de novo")
    }

    /** Corpo do job (ExecutorOperacoesVendaFutura). Idempotente por [operacao]. */
    fun executar(contrato: Int, docEntry: Int, pedido: PedidoDevolucaoEntrega, operacao: String, usuario: User): List<DocumentoGerado> =
        trava.executar(contrato) { verificar ->
            val nota = invoiceService.getById(docEntry).tryGetValue<Invoice>()
            val devolucao = devolucaoDaOperacao(operacao) ?: emitir(contrato, nota, pedido, operacao, usuario, verificar)
            verificar()
            garantirNotaDevolucaoConciliadas(nota, devolucao)
            val vfdv = estornoService.estornar(devolucao, listOf(docEntry))
            val vfet = conciliacao.vfetAtivo(nota)
            conciliacao.conciliar(docEntry, vfet)
            logger.info("Devolucao {} da entrega NF {} (contrato {}) emitida pelo portal por {}; VFDV {}",
                devolucao.docNum, nota.docNum, contrato, usuario.name, vfdv.JdtNum)
            historico?.registrar(contrato, TipoEventoContrato.ENTREGA_DEVOLVIDA,
                DocumentoEvento("ORIN", devolucao.docEntry, devolucao.docNum?.toIntOrNull()),
                valor = devolucao.DocTotal?.toBigDecimalOrNull(),
                detalhe = "Devolucao da NF ${nota.docNum}; estorno da reclassificacao no lancamento ${vfdv.JdtNum}")
            reabrirContrato(contrato, devolucao)
            listOfNotNull(
                DocumentoGerado("DEVOLUCAO", devolucao.docEntry!!, devolucao.docNum?.toIntOrNull()),
                vfdv.JdtNum?.let { DocumentoGerado("VFDV", it, it) },
            )
        }

    /**
     * Sem isso o contrato entregue/concluido so voltava para aberto no proximo ConcluiContratosSchedule
     * (ate 30 min). A devolucao ja foi gravada: falha aqui so fica no log, e o schedule reabre depois.
     */
    private fun reabrirContrato(contrato: Int, devolucao: Invoice) = try {
        statusContrato?.reabrirSeEntregaDesfeita(contrato, motivo = "devolucao ${devolucao.docNum} pelo portal")
    } catch (e: Exception) {
        logger.warn("Contrato {}: status nao revisado apos a devolucao {}; o schedule revisa", contrato, devolucao.docNum, e)
    }

    private fun emitir(contrato: Int, nota: Invoice, pedido: PedidoDevolucaoEntrega, operacao: String,
                       usuario: User, verificar: () -> Unit): Invoice {
        val previa = avaliar(contrato, nota, usuario, naOperacao = true)
        if (previa.bloqueios.isNotEmpty())
            throw IllegalStateException(previa.bloqueios.joinToString("; "))
        val linhas = linhasDaDevolucao(nota, previa, pedido)
        val vfet = conciliacao.vfetAtivo(nota)
        val anteriores = reconciliacoes.reconciliacaoEntre(nota.docEntry!!, DocumentTypes.oInvoices.value, vfet, DocumentTypes.oJournalEntries.value)
        if (anteriores.size > 1)
            throw IllegalStateException("Mais de uma conciliacao entre a nota ${nota.docNum} e a reclassificacao; resolva no SAP")
        val marcas = "{ \"U_conciliar_automatico\" : \"${if (nota.U_vf_estornada == 1) "0" else "1"}\", \"U_vf_estornada\" : \"${nota.U_vf_estornada}\"}"

        // Tudo ate o POST da ORIN: qualquer falha que comprovadamente aconteceu antes dele (marca, cancelamento
        // parcial da conciliacao, trava perdida no verificar, erro fora do SAP) ou a recusa do SAP no POST
        // devolvem a nota ao estado anterior. Sem resposta do POST (timeout) nada e desfeito: a ORIN pode ter
        // entrado e a nova tentativa com a mesma operacao a acha por U_operacao_portal.
        var postSemResposta = false
        val gravada = try {
            // marca antes de reabrir: com U_conciliar_automatico = 1 o schedule de reclassificacao
            // reconciliaria a nota aberta com o VFET de novo no meio da operacao
            invoiceService.update("{ \"U_conciliar_automatico\" : \"0\", \"U_vf_estornada\" : \"1\"}", nota.docEntry.toString())
            anteriores.forEach { cancelar(it) }
            verificar()
            val payload = DevolucaoEntregaPayload(nota.CardCode, linhas, nota.getBPL_IDAssignedToInvoice()).also {
                it.U_venda_futura = contrato
                it.U_operacao_portal = operacao
                it.salesPersonCode = nota.salesPersonCode
                it.comments = "Devolucao da entrega NF ${nota.docNum} do contrato $contrato pelo portal (${usuario.name})"
            }
            try {
                creditNotesService.save(payload).tryGetValue<Invoice>()
            } catch (e: Exception) {
                if (e is SapGenericException || e is HttpClientErrorException)
                    throw IllegalStateException("O SAP recusou a devolucao: ${e.message}.", e)
                postSemResposta = true
                throw e
            }
        } catch (e: Exception) {
            if (postSemResposta) throw e
            restaurar(nota, vfet, marcas)
            throw IllegalStateException("${e.message ?: "A devolucao nao foi emitida"} A nota voltou ao estado anterior.", e)
        }
        return creditNotesService.getById(gravada.docEntry!!).tryGetValue<Invoice>()
    }

    private fun restaurar(nota: Invoice, vfet: Int, marcas: String) {
        try {
            conciliacao.conciliar(nota.docEntry!!, vfet)
            invoiceService.update(marcas, nota.docEntry.toString())
        } catch (e: Exception) {
            logger.error("Nao foi possivel refazer a conciliacao da nota {} depois da falha da devolucao", nota.docNum, e)
            throw IllegalStateException("A devolucao nao foi emitida e a conciliacao anterior da nota ${nota.docNum} " +
                "nao pode ser refeita (${e.message}); confira no SAP")
        }
    }

    internal fun linhasDaDevolucao(nota: Invoice, previa: PreviaDevolucaoEntrega, pedido: PedidoDevolucaoEntrega): List<DocumentLines> {
        val pedidas = pedido.linhas.filter { it.quantidade.signum() > 0 }
        require(pedidas.isNotEmpty()) { "Informe a quantidade a devolver em pelo menos uma linha" }
        require(pedidas.map { it.linha }.toSet().size == pedidas.size) { "Linha repetida no pedido de devolucao" }
        return pedidas.map { pedida ->
            val disponivel = previa.linhas.firstOrNull { it.linha == pedida.linha }
                ?: throw IllegalArgumentException("A linha ${pedida.linha} nao existe na nota ${nota.docNum}")
            require(pedida.quantidade <= disponivel.disponivel) {
                "Linha ${pedida.linha} (${disponivel.item}): pedido ${pedida.quantidade.toPlainString()}, disponivel ${disponivel.disponivel.toPlainString()}"
            }
            val original = nota.DocumentLines.first { it.LineNum == pedida.linha }
            Product(original.ItemCode!!, pedida.quantidade.toPlainString(), "", null).also {
                it.BaseType = DocumentTypes.oInvoices.value
                it.BaseEntry = nota.docEntry
                it.BaseLine = pedida.linha
                it.BatchNumbers = lotes(original, disponivel, pedida.quantidade)
            }
        }
    }

    /**
     * Lote: com um so lote, devolve dele. Com varios, so a linha inteira sem devolucao anterior (todos
     * os lotes como estao); parcial de varios lotes nao da para escolher daqui e vai para o SAP.
     */
    private fun lotes(original: DocumentLines, linha: LinhaDevolucaoEntrega, quantidade: BigDecimal) =
        when {
            original.BatchNumbers.isEmpty() -> listOf()
            original.BatchNumbers.size == 1 -> original.BatchNumbers.map {
                br.andrew.sap.model.producao.BatchStock(it.BatchNumber, quantidade.toPlainString(), null, linha.linha)
            }
            linha.devolvido.signum() == 0 && quantidade.compareTo(linha.entregue) == 0 -> original.BatchNumbers.map {
                br.andrew.sap.model.producao.BatchStock(it.BatchNumber, it.Quantity, null, linha.linha)
            }
            else -> throw IllegalArgumentException("Linha ${linha.linha} (${linha.item}) tem mais de um lote: devolucao parcial dela e feita no SAP")
        }

    private fun garantirNotaDevolucaoConciliadas(nota: Invoice, devolucao: Invoice) {
        if (reconciliacoes.reconciliacaoEntre(devolucao.docEntry!!, DocumentTypes.oCreditNotes.value,
                nota.docEntry!!, DocumentTypes.oInvoices.value).isNotEmpty())
            return
        // o SAP costuma conciliar a devolucao copiada com a nota sozinho; se nao fez, concilia aqui pelos
        // saldos em aberto (parcial e segunda devolucao nao fecham pelo total da nota)
        conciliacao.conciliarNotaDevolucao(nota.docEntry!!, devolucao.docEntry!!)
    }

    private fun devolucaoDaOperacao(operacao: String): Invoice? {
        val achadas = creditNotesService.get(Filter(Predicate("U_operacao_portal", operacao, Condicao.EQUAL)))
            .tryGetValues<Invoice>()
            .filter { it.Cancelled != Cancelled.tYES }
        if (achadas.size > 1)
            throw IllegalStateException("Mais de uma devolucao gravada para a operacao $operacao; confira no SAP")
        return achadas.firstOrNull()?.let { creditNotesService.getById(it.docEntry!!).tryGetValue<Invoice>() }
    }

    private fun quantidadesDevolvidas(nota: Int): Map<Int, BigDecimal> =
        odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-quantidade-devolvida.sql"), mapOf("nota" to nota), 500)
            .rows.associate { it["Linha"].toString().toBigDecimal().intValueExact() to it["Devolvido"].toString().toBigDecimal() }

    private fun cancelar(recon: RecomNum) =
        reconciliacoes.serviceCancel("{ \"InternalReconciliationParams\": { \"ReconNum\": \"${recon.ReconNum}\"} }")
}
