package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.abstracts.nadaEnviado
import br.andrew.sap.services.comercial.emReais
import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.AdditionalExpenses
import br.andrew.sap.model.sap.documents.base.DespesaLinha
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.AdiantamentoContratoService
import br.andrew.sap.services.comercial.ClasseAdiantamento
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.devolucao.v2.AcoesDevolucaoServiceLayer
import br.andrew.sap.services.comercial.devolucao.v2.AdiantamentoApropriacao
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.Bloqueio
import br.andrew.sap.services.comercial.devolucao.v2.CentavosDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.DisponibilidadeDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.DocumentoApropriacao
import br.andrew.sap.services.comercial.devolucao.v2.ExtraApropriacao
import br.andrew.sap.services.comercial.devolucao.v2.ExtraPlano
import br.andrew.sap.services.comercial.devolucao.v2.MarcasNotaDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.ParametrosFiscais
import br.andrew.sap.services.comercial.devolucao.v2.ParametrosFiscaisDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.PedidoDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.PlanoApropriacao
import br.andrew.sap.services.comercial.devolucao.v2.PreviaApropriacao
import br.andrew.sap.services.comercial.devolucao.v2.PreviaDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.SelecaoDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.SelecaoPrevia
import br.andrew.sap.services.comercial.devolucao.v2.SelecaoValidada
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.comercial.operacao.ErroComCodigo
import br.andrew.sap.services.comercial.operacao.ResultadoOperacao
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal
import java.math.RoundingMode

/** Devolucao fiscal (ORIN) copiada da nota; os UDFs extras so existem neste payload. */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class DevolucaoEntregaPayload(cardCode: String, linhas: List<DocumentLines>, filial: String) :
    CreditNotes(cardCode, null, linhas, filial) {
    // A TN 88 (SBO_SP_VALIDACAO_VENDA_FUTURA) recusa ORIN incluida com 0 (conferido em HMG 2026-12-18).
    // Entra com 1; o schedule estorno() deixa em paz a ORIN com U_operacao_portal (o VFDV e a conciliacao
    // sao da operacao) e a operacao volta a marca para 0 no fim (marcarDevolucaoConcluida).
    @JsonProperty("U_conciliar_automatico")
    var U_conciliar_automatico: String = "1"
    // correlacao da operacao: a nova tentativa acha a devolucao ja gravada em vez de duplicar
    @JsonProperty("U_operacao_portal")
    var U_operacao_portal: String? = null
    @JsonProperty("U_vf_contexto")
    var U_vf_contexto: String? = null
    @JsonProperty("U_TX_NatOp")
    var U_TX_NatOp: String? = null
    // vinculo fiscal com a NF devolvida (RIN21); o SAP nao cria sozinho
    @get:JsonProperty("DocumentReferences")
    var documentReferences: List<ReferenciaNota> = listOf()
}

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
class ReferenciaNota(val refDocEntr: Int) {
    val refObjType: String = "rot_SalesInvoice"
}

/** A previa que a tela confirmou nao e mais a do SAP: nada foi gravado; a tela abre a previa de novo. */
class PreviaDivergenteException(mensagem: String) : IllegalStateException(mensagem), ErroComCodigo {
    override val codigo = "PREVIA_DIVERGENTE"
}

/** Tudo o que a previa e a operacao leem do SAP, montado do mesmo jeito nas duas. */
internal data class AnaliseDevolucao(
    val nota: Invoice,
    val previa: PreviaDevolucaoEntrega,
    val selecao: SelecaoValidada?,
    val plano: PlanoApropriacao?,
    val reclassificacao: Reclassificacao?,
    val conciliacaoNota: RecomNum?,
    val fiscal: ParametrosFiscais,
)

/** O que o changeset da devolucao gravou. [apropriacaoCancelada] = nula quando a nota nao estava apropriada. */
class DevolucaoNaoGravadaException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause), ErroComCodigo {
    override val codigo = "NADA_GRAVADO"
}
class DevolucaoNaoGravadaArgumentoException(message: String, cause: Throwable) : IllegalArgumentException(message, cause), ErroComCodigo {
    override val codigo = "NADA_GRAVADO"
}
class DevolucaoResultadoIncertoException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause), ErroComCodigo {
    override val codigo = "RESULTADO_INCERTO"
}
class DevolucaoGravadaParcialException(cause: Throwable) : IllegalStateException(
    "A devolução já foi gravada no SAP, mas o processamento não terminou. Repita com a mesma confirmação ou procure o financeiro; não faça outra devolução. ${cause.message.orEmpty()}", cause), ErroComCodigo {
    override val codigo = "GRAVADO_PARCIAL"
}

/** [terminada] = a marca que so sai no ultimo passo ja saiu. */
private class DevolucaoGravada(val devolucao: Invoice, val terminada: Boolean)

@JsonIgnoreProperties(ignoreUnknown = true)
internal class MarcaDevolucao(@param:JsonProperty("U_conciliar_automatico") val U_conciliar_automatico: String? = null)

internal data class Emissao(val devolucao: Invoice, val apropriacaoCancelada: DocumentoGerado?, val originais: List<Int>)

/**
 * Devolucao (total ou parcial) de nota de entrega de venda futura pelo portal, apropriada ou nao
 * (ClickUp 17tvzmuyvat; desenho em .tasks/2026-12-18-vf-devolucao-v2-*).
 *
 * Dentro da trava do contrato a operacao refaz a previa inteira (disponibilidade e selecao da Frente B,
 * PlanoApropriacao, parametros fiscais) e confere a assinatura que a tela confirmou: mudou = 409
 * PREVIA_DIVERGENTE sem gravar nada. Depois, UM changeset (atomico no Service Layer, conferido em HMG):
 *  a. marcas da nota (U_conciliar_automatico 0, U_vf_estornada 1): os dois schedules deixam a nota em paz;
 *  b. cancela a conciliacao nota x VFET (R-AR), se houver;
 *  c. cancela a conciliacao da redutora (R-RED), se apropriada;
 *  d. cancela a apropriacao com data de HOJE (InvoicesService_Cancel2); o SAP desfaz o saque do adiantamento;
 *  e. estorna cada ganho de sobra / perda de spread da R-RED com um lancamento oposto de HOJE (o Cancel do
 *     lancamento lanca na data do original);
 *  f. volta o VFET de VFEC para VFET;
 *  g. grava a ORIN (linhas da selecao, parametros fiscais, U_operacao_portal).
 * Recusa do SAP = nada foi alterado. Sem resposta = a nova tentativa acha a ORIN por U_operacao_portal
 * (o changeset e tudo ou nada) e segue dos passos seguintes, todos idempotentes pelos saldos em aberto:
 *  h. nota x ORIN conciliadas; i. VFDV pela redutora; j. nota + VFDVs x VFET (lado do cliente);
 *  k. fecha a redutora e reapropria o saldo que fica na nota (ApropriacaoDevolucaoService); sem adiantamento
 *     que cubra, termina com aviso e o saldo fica para a baixa manual;
 *  l. ORIN com U_conciliar_automatico 0; m. historico do contrato.
 */
@Service
class DevolucaoEntregaVendaFuturaService(
    private val invoiceService: InvoiceService,
    private val creditNotesService: CreditNotesService,
    private val reconciliacoes: InternalReconciliationsService,
    private val estornoService: EstornoReclassificacaoVendaFuturaService,
    private val conciliacao: ConciliacaoDevolucaoEntregaService,
    private val trava: TravaContratoVendaFutura,
    private val adiantamentos: AdiantamentoContratoService,
    private val disponibilidade: DisponibilidadeDevolucaoEntrega,
    private val selecaoService: SelecaoDevolucaoEntrega,
    private val parametrosFiscais: ParametrosFiscaisDevolucao,
    private val apropriacaoDevolucao: ApropriacaoDevolucaoService,
    private val acoes: AcoesDevolucaoServiceLayer,
    private val batch: BatchService,
    private val lancamentos: JournalEntriesService,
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
        private const val LIMITE_PREVIA_MS = 1500L

        fun podeEmitir(auth: Any?): Boolean = auth is User && ("admin" in auth.roles || PAPEL in auth.roles)

        private fun dinheiro(valor: BigDecimal) = valor.setScale(2, RoundingMode.HALF_UP)

        /**
         * Para onde vai o que a devolucao libera, com os mesmos valores da tabela da previa. [conferido] = os adiantamentos
         * do contrato foram lidos e cobrem a nota; sem isso ja ha outro aviso e o destino do valor nao e prometido.
         */
        internal fun avisoValorLiberado(liberado: BigDecimal, reapropriado: BigDecimal, disponivel: BigDecimal, conferido: Boolean): String {
            val destino = when {
                !conferido -> ""
                reapropriado.signum() > 0 -> " Desse saldo do contrato, ${reapropriado.emReais()} voltam para esta nota e " +
                    "${disponivel.emReais()} ficam disponíveis para outras notas do contrato."
                else -> " O contrato fica com ${disponivel.emReais()} disponíveis para outras notas."
            }
            return "A devolução libera ${liberado.emReais()} que estavam apropriados nesta nota.$destino " +
                "A devolução de dinheiro ao cliente é feita com o financeiro."
        }

        /**
         * Assinatura da previa (INTERFACE §3): selecao (ou a versao da disponibilidade, sem selecao), estado da
         * apropriacao, conciliacao nota x VFET, dinheiro (2 casas) e parametros fiscais.
         */
        internal fun assinatura(base: String, plano: PlanoApropriacao?, conciliacaoNota: Int?, valorDevolucao: BigDecimal,
                                valorLiberado: BigDecimal, fiscal: ParametrosFiscais): String = PlanoApropriacao.hash(buildString {
            append("sel=").append(base)
            append("|plano=").append(plano?.estado() ?: "-")
            append("|rar=").append(conciliacaoNota ?: "-")
            append("|dev=").append(dinheiro(valorDevolucao).toPlainString())
            append("|lib=").append(dinheiro(valorLiberado).toPlainString())
            append("|fiscal=").append(fiscal.status).append(':').append(fiscal.sequencia ?: "-").append(':')
                .append(fiscal.serie ?: "-").append(':').append(fiscal.modelo ?: "-")
            fiscal.linhas.sortedBy { it.linha }.forEach {
                append(';').append(it.linha).append('=').append(it.utilizacao ?: "-").append('/').append(it.cfop ?: "-")
                append('/').append(it.precoNegociado?.toPlainString() ?: "-").append('/').append(it.precoBase?.toPlainString() ?: "-")
                    .append('/').append(it.deposito ?: "-")
                it.despesas.forEach { d ->
                    append("/dl:").append(d.codigo).append(':').append(d.grupo).append(':').append(d.valor.toPlainString())
                }
            }
            append("|natop=").append(fiscal.naturezaOperacao ?: "-").append("|ref=").append(fiscal.notaReferenciada ?: "-")
            append("|anexo=").append(fiscal.anexo ?: "-").append("|frete=")
            fiscal.frete?.let {
                append(it.codigo).append('/').append(it.linha).append('/').append(it.valor.toPlainString()).append('/')
                    .append(it.negociado?.toPlainString() ?: "-")
            } ?: append('-')
        })
    }

    private fun exigirFilial(nota: Invoice, usuario: User): String {
        val filial = nota.getBPL_IDAssignedToInvoice()
        if ("admin" !in usuario.roles && filial.toIntOrNull() !in usuario.bussinesPlace)
            throw IllegalArgumentException(usuario.recusaPorFilial("Você não tem acesso à filial $filial da nota ${nota.docNum}."))
        return filial
    }

    /** GET: cabecalho, linhas, apropriacao e bloqueios gerais (botao da linha). POST: com a selecao e o valor. */
    fun previa(contrato: Int, docEntry: Int, usuario: User, pedido: PedidoDevolucaoEntrega? = null): PreviaDevolucaoEntrega {
        val inicio = System.currentTimeMillis()
        val nota = invoiceService.getById(docEntry).tryGetValue<Invoice>()
        return analisar(contrato, nota, usuario, pedido).previa.also {
            val ms = System.currentTimeMillis() - inicio
            if (ms > LIMITE_PREVIA_MS) logger.warn("Previa da devolucao da NF {} (contrato {}) levou {} ms", nota.docNum, contrato, ms)
            else logger.debug("Previa da devolucao da NF {} (contrato {}) em {} ms", nota.docNum, contrato, ms)
        }
    }

    internal fun analisar(contrato: Int, nota: Invoice, usuario: User, pedido: PedidoDevolucaoEntrega?): AnaliseDevolucao {
        if (nota.U_venda_futura != contrato)
            throw IllegalArgumentException("A nota ${nota.docNum} não pertence ao contrato $contrato")
        val filial = exigirFilial(nota, usuario)
        val docEntry = nota.docEntry!!
        val bloqueios = mutableListOf<Bloqueio>()
        val avisos = mutableListOf<String>()

        val itens = disponibilidade.consultar(contrato, docEntry, usuario)
        bloqueios += itens.bloqueios
        if (itens.linhas.none { it.disponivel.signum() > 0 })
            bloqueios += Bloqueio("NADA_A_DEVOLVER", "Toda a quantidade da nota já foi devolvida.")

        val reclassificacao = try {
            conciliacao.reclassificacao(nota)
        } catch (e: IllegalStateException) {
            bloqueios += Bloqueio("RECLASSIFICACAO", e.message ?: "Reclassificação da entrega não encontrada.")
            null
        }
        val plano = reclassificacao?.let { apropriacaoDevolucao.planejar(docEntry, it.transId, it.codigo) }
        plano?.let { bloqueios += it.bloqueios }
        var conciliacaoNota: RecomNum? = null
        if (reclassificacao != null) {
            val anteriores = reconciliacoes.reconciliacaoEntre(docEntry, DocumentTypes.oInvoices.value,
                reclassificacao.transId, DocumentTypes.oJournalEntries.value)
            if (anteriores.size > 1)
                bloqueios += Bloqueio("CONCILIACAO_NOTA_MULTIPLA", "A nota tem mais de uma conciliação com a reclassificação; resolva no SAP.")
            conciliacaoNota = anteriores.singleOrNull()
            bloqueios += pendencias(nota, reclassificacao.transId)
        }
        val outros = reconciliacoes.contrapartidasReconciliacao(docEntry, DocumentTypes.oInvoices.value)
            .filter { it !in TIPOS_CONCILIACAO_ACEITOS }.distinct()
        if (outros.isNotEmpty())
            bloqueios += Bloqueio("CONCILIACAO_NAO_ESPERADA", "A nota tem conciliações não esperadas (tipos ${outros.joinToString()}), " +
                "por exemplo pagamento; resolva no SAP.")

        val validada = pedido?.let { selecaoService.validar(itens, it, disponibilidade.casasQuantidade(docEntry)) }
        val fiscal = parametrosFiscais.resolver(nota, validada?.linhasOrin ?: listOf())
        val totalNota = BigDecimal(nota.DocTotal ?: "0")
        val selecao = validada?.let { selecaoService.comFreteEnviado(it, fiscal) }?.let {
            if (plano == null) it else selecaoService.fecharNota(it, itens, dinheiro(totalNota - plano.totalDevolvido))
        }
        selecao?.let { bloqueios += it.bloqueios; avisos += it.avisos }
        bloqueios += fiscal.bloqueios
        if (fiscal.status != "PRONTO" && fiscal.bloqueios.isEmpty())
            bloqueios += Bloqueio("FISCAL_PENDENTE", "Os parâmetros fiscais da devolução não estão prontos.")

        val valorDevolucao = selecao?.valorDevolucaoEstimado ?: BigDecimal.ZERO
        val valorLiberado = plano?.valorLiberado ?: BigDecimal.ZERO
        // estimativa: o valor real sai do DocTotal da ORIN gravada (passo k)
        val valorReapropriado = if (selecao == null) BigDecimal.ZERO
            else dinheiro((totalNota - (plano?.totalDevolvido ?: BigDecimal.ZERO) - valorDevolucao).max(BigDecimal.ZERO))
                .let { if (CentavosDevolucao.residuo(it)) BigDecimal.ZERO.setScale(2) else it }
        val livre = adiantamentoLivre(contrato)
        val disponivelOutras = dinheiro(((livre ?: BigDecimal.ZERO) + valorLiberado - valorReapropriado).max(BigDecimal.ZERO))
        if (selecao != null && valorReapropriado.signum() > 0) {
            if (livre == null)
                avisos += "Não foi possível conferir os adiantamentos livres do contrato; se não cobrirem o saldo de " +
                    "${valorReapropriado.emReais()} que fica na nota, ele aguarda baixa manual."
            else if (livre + valorLiberado < valorReapropriado)
                avisos += "Os adiantamentos do contrato não cobrem o saldo estimado de ${valorReapropriado.emReais()} que fica na nota: " +
                    "depois da devolução ele aguarda baixa manual."
        }
        if (valorLiberado.signum() > 0)
            avisos += avisoValorLiberado(valorLiberado, valorReapropriado, disponivelOutras, conferido = livre != null &&
                livre + valorLiberado >= valorReapropriado)

        val apropriacao = PreviaApropriacao(
            situacao = plano?.situacao?.name ?: "NAO_APROPRIADA",
            documento = plano?.apropriacao?.let { DocumentoApropriacao(it.docEntry, it.docNum, it.data, dinheiro(it.valor)) },
            adiantamentos = plano?.saques.orEmpty().map { AdiantamentoApropriacao(it.adiantamento, it.adiantamentoNum, dinheiro(it.valor)) },
            extras = plano?.extras.orEmpty().map { ExtraApropriacao(it.tipo, it.transId, dinheiro(it.valor)) },
            valorLiberado = dinheiro(valorLiberado),
            valorReapropriado = valorReapropriado,
            valorDisponivelOutrasNotas = disponivelOutras,
            dataLancamentoCancelamento = plano?.dataHoje ?: "",
        )
        val unicos = bloqueios.distinct()
        val previa = PreviaDevolucaoEntrega(
            contrato, docEntry, nota.docNum, nota.CardCode, nota.cardName, filial, totalNota, itens.linhas,
            selecao?.let { SelecaoPrevia(it.valorMercadoria, it.valorFrete, it.valorDevolucaoEstimado) },
            apropriacao, fiscal, unicos, avisos.distinct(),
            assinatura(selecao?.assinaturaSelecao ?: itens.versao, plano, conciliacaoNota?.ReconNum, valorDevolucao, valorLiberado, fiscal),
        )
        return AnaliseDevolucao(nota, previa, selecao, plano, reclassificacao, conciliacaoNota, fiscal)
    }

    /** Adiantamentos fechados do contrato, nao devolvidos, menos o que ja foi sacado. Falha = null (so aviso). */
    private fun adiantamentoLivre(contrato: Int): BigDecimal? = try {
        adiantamentos.classificar(contrato)
            .filter { it.DocStatus == "C" && it.classe() !in setOf(ClasseAdiantamento.CANCELADO, ClasseAdiantamento.DEVOLVIDO) }
            .fold(BigDecimal.ZERO) { total, it -> total + it.DocTotal - it.Apropriado }
    } catch (e: Exception) {
        logger.warn("Nao foi possivel somar os adiantamentos livres do contrato {}", contrato, e)
        null
    }

    /**
     * Uma operacao anterior que parou no meio tem que terminar antes de outra devolucao da mesma nota: ORIN do
     * portal sem VFDV, ou nota/VFDV/VFET com saldo em aberto. Falha na consulta tambem bloqueia.
     */
    private fun pendencias(nota: Invoice, vfet: Int): List<Bloqueio> = try {
        val semEstorno = conciliacao.devolucoesSemEstorno(nota.docEntry!!)
        val abertas = conciliacao.partidas(nota.docEntry!!, vfet)
        semEstorno.map {
            if (it.operacao.isNullOrBlank())
                Bloqueio("DEVOLUCAO_PENDENTE", "A devolução Nº ${it.docNum ?: it.docEntry} desta nota foi feita no SAP e ainda não tem " +
                    "o estorno VFDV. Aguarde o processamento automático ou procure o financeiro.")
            else
            Bloqueio("DEVOLUCAO_PENDENTE", "A devolução Nº ${it.docNum ?: it.docEntry} desta nota ainda não terminou (sem o estorno VFDV). " +
                "Conclua essa devolução ou procure o financeiro.")
        } + if (abertas.isEmpty() || semEstorno.isNotEmpty()) emptyList() else listOf(Bloqueio("RECUPERACAO_PENDENTE",
            "A nota está reaberta sem conciliação com a reclassificação (VFET), recuperação pendente de uma operação anterior " +
                "(${abertas.joinToString { "${it.origem} ${it.transId}" }}). Conclua a devolução pendente ou procure o financeiro."))
    } catch (e: Exception) {
        logger.warn("Nao foi possivel conferir pendencias de devolucao da nota {}", nota.docNum, e)
        listOf(Bloqueio("PENDENCIA_NAO_VERIFICADA", "Não foi possível conferir se há devolução pendente desta nota; tente novamente."))
    }

    /** A devolucao desta nota que o portal gravou e nao terminou; nulo = nenhuma. Le o SAP: nao depende da chave guardada no navegador. */
    fun pendente(contrato: Int, docEntry: Int, usuario: User): DevolucaoPendente? {
        val pendentes = conciliacao.devolucoesDoPortalPendentes(contrato, docEntry)
        if (pendentes.any { "admin" !in usuario.roles && it.filial !in usuario.bussinesPlace })
            throw IllegalArgumentException(usuario.recusaPorFilial("Você não tem acesso à filial da nota."))
        check(pendentes.size <= 1) { "Esta nota tem mais de uma devolução do portal pendente " +
            "(${pendentes.joinToString { "Nº ${it.docNum ?: it.docEntry}" }}); procure o financeiro." }
        return pendentes.singleOrNull()
    }

    /** Termina a devolucao ja gravada pela [operacao]; nunca emite outra. */
    fun concluir(contrato: Int, docEntry: Int, operacao: String, usuario: User): ResultadoOperacao =
        executar(contrato, docEntry, null, operacao, usuario)

    /** Corpo do job (ExecutorOperacoesVendaFutura). Idempotente por [operacao]. Sem [pedido], so termina a que ja foi gravada. */
    fun executar(contrato: Int, docEntry: Int, pedido: PedidoDevolucaoEntrega?, operacao: String, usuario: User): ResultadoOperacao =
        trava.executar(contrato) operacao@{ verificar ->
            val nota = invoiceService.getById(docEntry).tryGetValue<Invoice>()
            if (nota.U_venda_futura != contrato)
                throw IllegalArgumentException("A nota ${nota.docNum} não pertence ao contrato $contrato")
            exigirFilial(nota, usuario)
            val existente = devolucaoDaOperacao(operacao)
            // chave antiga depois do fim: os passos de novo dobrariam o historico e mexeriam na apropriacao de uma devolucao posterior da nota
            if (existente != null && existente.terminada) {
                logger.info("Devolucao {} da operacao {} ja estava concluida; nada foi refeito", existente.devolucao.docNum, operacao)
                return@operacao ResultadoOperacao(listOf(DocumentoGerado("DEVOLUCAO", existente.devolucao.docEntry!!, existente.devolucao.docNum?.toIntOrNull())))
            }
            val emissao = existente?.let { recuperarEmissao(it.devolucao) }
                ?: emitir(contrato, nota, pedido ?: throw DevolucaoNaoGravadaException("A devolução pendente não foi encontrada no SAP; " +
                    "nada foi alterado. Atualize a tela."), operacao, usuario, verificar)
            val devolucao = emissao.devolucao
            try {
            verificar()
            garantirNotaDevolucaoConciliadas(nota, devolucao)
            // a apropriacao foi cancelada no changeset; uma ativa agora e a reapropriacao desta operacao
            val vfdv = estornoService.estornar(devolucao, listOf(docEntry), semApropriacao = true)
            verificar()
            val reclassificacao = conciliacao.reclassificacao(nota)
            conciliacao.conciliar(docEntry, reclassificacao.transId)
            verificar()
            val redutora = apropriacaoDevolucao.fecharRedutora(nota, reclassificacao.transId, operacao, emissao.originais,
                devolucao.docNum ?: devolucao.docEntry.toString(), { conciliacao.reclassificacao(nota).codigo }, verificar)
            // antes da marca: parando logo depois dela, a nova tentativa nao passaria mais por aqui. Repetido, o Code fixo nao duplica
            historico?.registrar(contrato, TipoEventoContrato.ENTREGA_DEVOLVIDA,
                DocumentoEvento("ORIN", devolucao.docEntry, devolucao.docNum?.toIntOrNull()),
                valor = devolucao.DocTotal?.toBigDecimalOrNull(),
                detalhe = (listOf("Devolução da NF ${nota.docNum}; estorno da reclassificação no lançamento ${vfdv.JdtNum}") +
                    redutora.avisos).joinToString("; "))
            redutora.apropriacao?.takeIf { redutora.valorReapropriado.signum() > 0 }?.let {
                historico?.registrar(contrato, TipoEventoContrato.APROPRIACAO_REFEITA, DocumentoEvento("OINV", it.docEntry, it.docNum),
                    valor = redutora.valorReapropriado, detalhe = "Saldo da NF ${nota.docNum} depois da devolução ${devolucao.docNum}")
            }
            marcarDevolucaoConcluida(devolucao)
            logger.info("Devolucao {} da entrega NF {} (contrato {}) emitida pelo portal; VFDV {}; apropriacao cancelada {}; reapropriada {}",
                devolucao.docNum, nota.docNum, contrato, vfdv.JdtNum, emissao.apropriacaoCancelada?.docEntry, redutora.apropriacao?.docEntry)
            reabrirContrato(contrato, devolucao)
            ResultadoOperacao(listOfNotNull(
                DocumentoGerado("DEVOLUCAO", devolucao.docEntry!!, devolucao.docNum?.toIntOrNull()),
                vfdv.JdtNum?.let { DocumentoGerado("VFDV", it, it) },
                emissao.apropriacaoCancelada,
                redutora.apropriacao,
            ), redutora.avisos)
            } catch (e: Exception) {
                throw DevolucaoGravadaParcialException(e)
            }
        }

    /**
     * Sem isso o contrato entregue/concluido so voltava para aberto no proximo ConcluiContratosSchedule
     * (ate 30 min). A devolucao ja foi gravada: falha aqui so fica no log, e o schedule reabre depois.
     */
    private fun reabrirContrato(contrato: Int, devolucao: Invoice) = try {
        statusContrato?.reabrirSeEntregaDesfeita(contrato, motivo = "devolução ${devolucao.docNum} pelo portal")
    } catch (e: Exception) {
        logger.warn("Contrato {}: status nao revisado apos a devolucao {}; o schedule revisa", contrato, devolucao.docNum, e)
    }

    private fun emitir(contrato: Int, nota: Invoice, pedido: PedidoDevolucaoEntrega, operacao: String,
                       usuario: User, verificar: () -> Unit): Emissao {
        var enviado = false
        var gravou = false
        try {
        val analise = analisar(contrato, nota, usuario, pedido)
        val previa = analise.previa
        if (previa.bloqueios.isNotEmpty())
            throw IllegalStateException(previa.bloqueios.joinToString(" ") { it.mensagem })
        val esperada = pedido.previaEsperada
            ?: throw PreviaDivergenteException("A confirmação veio sem a prévia; abra a devolução de novo.")
        if (esperada.assinatura != previa.assinatura)
            throw PreviaDivergenteException("A prévia mudou desde a confirmação (estoque, apropriação, valores ou dados fiscais); " +
                "nada foi gravado. Abra a devolução de novo e confira.")
        val selecao = analise.selecao ?: throw IllegalStateException("Seleção da devolução ausente")
        val plano = analise.plano ?: throw IllegalStateException("Plano da apropriação ausente")
        val reclassificacao = analise.reclassificacao ?: throw IllegalStateException("Reclassificação da entrega ausente")
        val hoje = plano.dataHoje ?: throw IllegalStateException("Data do SAP indisponível")

        // le os extras antes de gravar qualquer coisa: lancamento fora do formato conhecido para aqui
        val estornos = plano.extras.map { estornoExtra(nota, it, hoje) }
        val lote = BatchList().add(BatchMethod.PATCH, MarcasNotaDevolucao(nota.docEntry!!), invoiceService)
        analise.conciliacaoNota?.let {
            lote.add(BatchMethod.POST, AcoesDevolucaoServiceLayer.corpoCancelarConciliacao(it.ReconNum), acoes.cancelarConciliacao)
        }
        val apropriacao = plano.apropriacao
        if (plano.apropriada) {
            val recon = plano.reconRedutora ?: throw IllegalStateException("Conciliação da apropriação não encontrada")
            lote.add(BatchMethod.POST, AcoesDevolucaoServiceLayer.corpoCancelarConciliacao(recon), acoes.cancelarConciliacao)
            lote.add(BatchMethod.POST, AcoesDevolucaoServiceLayer.corpoCancelarNota(apropriacao!!.docEntry, hoje), acoes.cancelarNotaComData)
        }
        estornos.forEach { lote.add(BatchMethod.POST, it, lancamentos) }
        if (reclassificacao.apropriada && !apropriacaoDevolucao.mesBloqueado(reclassificacao.transId))
            lote.add(BatchMethod.PATCH, UpdateTransactionCode(reclassificacao.transId.toString(), TransactionCodeTypes.VFET), lancamentos)
        val canceladaPlanejada = apropriacao?.takeIf { plano.apropriada }?.let {
            DocumentoGerado("APROPRIACAO_CANCELADA", it.docEntry, it.docNum?.toIntOrNull())
        }
        val originais = plano.saques.map { it.adiantamento }.distinct()
        val contexto = contextoDevolucao(canceladaPlanejada, originais)
        lote.add(BatchMethod.POST, payload(contrato, nota, selecao, analise.fiscal, operacao, usuario, contexto), creditNotesService)

        verificar()
        enviado = true
        try {
            batch.run(lote)
        } catch (e: BatchRecusadoException) {
            throw DevolucaoNaoGravadaException("O SAP recusou a devolução: ${e.message}; nada foi alterado.", e)
        } catch (e: Exception) {
            throw if (nadaEnviado(e)) SapIndisponivelException(e) else e
        }
        val gravada = devolucaoDaOperacao(operacao)?.devolucao
            ?: throw DevolucaoResultadoIncertoException("A devolução foi enviada ao SAP mas não foi encontrada pela operação $operacao; repita com a mesma confirmação.")
        gravou = true
        val cancelada = apropriacao?.takeIf { plano.apropriada }?.let {
            historico?.registrar(contrato, TipoEventoContrato.APROPRIACAO_DESFEITA, DocumentoEvento("OINV", it.docEntry, it.docNum?.toIntOrNull()),
                valor = plano.valorLiberado,
                detalhe = "Cancelada em $hoje para a devolução ${gravada.docNum} da NF ${nota.docNum}" +
                    (if (plano.extras.isEmpty()) "" else "; estornados ${plano.extras.joinToString { "${it.tipo} ${it.transId}" }}"))
            DocumentoGerado("APROPRIACAO_CANCELADA", it.docEntry, it.docNum?.toIntOrNull())
        }
        return Emissao(gravada, cancelada, originais)
        } catch (e: Exception) {
            if (gravou) throw DevolucaoGravadaParcialException(e)
            if (e is ErroComCodigo) throw e
            if (enviado) throw DevolucaoResultadoIncertoException("Não foi possível confirmar o resultado da devolução. Repita com a mesma confirmação ou procure o financeiro.", e)
            if (e is IllegalArgumentException) throw DevolucaoNaoGravadaArgumentoException(e.message ?: "Dados inválidos", e)
            throw DevolucaoNaoGravadaException(e.message ?: "Não foi possível preparar a devolução", e)
        }
    }

    /** Stored in the ORIN in the same changeset so a retry preserves draw order and audit context. */
    internal fun contextoDevolucao(cancelada: DocumentoGerado?, originais: List<Int>): String {
        require(originais.all { it > 0 } && (cancelada != null || originais.isEmpty())) { "Contexto de apropriação inválido" }
        val contexto = "v1|${cancelada?.docEntry ?: 0}|${cancelada?.docNum ?: 0}|${originais.distinct().joinToString(",")}"
        require(contexto.length <= 254) { "A lista de adiantamentos excede o limite do contexto; procure o financeiro." }
        return contexto
    }

    private fun recuperarEmissao(devolucao: Invoice): Emissao {
        try {
            val partes = devolucao.U_vf_contexto?.split('|') ?: error("Contexto original ausente")
            require(partes.size == 4 && partes[0] == "v1") { "Contexto original inválido" }
            val entry = partes[1].toInt()
            val numero = partes[2].toInt()
            val originais = if (partes[3].isEmpty()) emptyList() else partes[3].split(',').map { it.toInt() }
            require(entry >= 0 && numero >= 0 && originais.all { it > 0 } && (entry != 0 || (numero == 0 && originais.isEmpty())))
            val cancelada = if (entry == 0) null else DocumentoGerado("APROPRIACAO_CANCELADA", entry, numero.takeIf { it != 0 })
            return Emissao(devolucao, cancelada, originais.distinct())
        } catch (e: Exception) {
            throw DevolucaoGravadaParcialException(IllegalStateException(
                "Não foi possível recuperar o contexto da apropriação cancelada; procure o financeiro antes de continuar.", e))
        }
    }

    private fun payload(contrato: Int, nota: Invoice, selecao: SelecaoValidada, fiscal: ParametrosFiscais, operacao: String,
                        usuario: User, contexto: String): DevolucaoEntregaPayload {
        val porLinha = fiscal.linhas.associateBy { it.linha }
        selecao.linhasOrin.forEach { linha ->
            porLinha[linha.BaseLine]?.let { f ->
                // utilizacao e CFOP o SAP deriva da linha da nota: nao vao no payload
                linha.U_preco_negociado = f.precoNegociado?.toDouble()
                linha.U_preco_base = f.precoBase?.toDouble()
                linha.WarehouseCode = f.deposito
                linha.DocumentLineAdditionalExpenses = f.despesas.map { d -> DespesaLinha(d.codigo, d.valor.toDouble(), d.grupo) }
            }
        }
        return DevolucaoEntregaPayload(nota.CardCode, selecao.linhasOrin, nota.getBPL_IDAssignedToInvoice()).also {
            it.U_venda_futura = contrato
            it.U_operacao_portal = operacao
            it.U_vf_contexto = contexto
            it.salesPersonCode = nota.salesPersonCode
            it.comments = "Devolucao da entrega NF ${nota.docNum} do contrato $contrato pelo portal (${usuario.name})"
            it.U_TX_NatOp = fiscal.naturezaOperacao
            it.documentReferences = listOfNotNull(fiscal.notaReferenciada?.let { n -> ReferenciaNota(n) })
            // sem o anexo da nota o Service Layer recusa ("Attachments folder not defined")
            it.AttachmentEntry = fiscal.anexo
            // mesmas marcas das devolucoes de entrega feitas no SAP (63/63 e 55/63 em producao)
            it.U_entrega_vf = 1
            it.U_vf_estornada = 1
            fiscal.frete?.let { f ->
                it.documentAdditionalExpenses = mutableListOf(AdditionalExpenses(f.codigo, f.valor.toDouble()).also { d ->
                    d.U_frete_negociado = f.negociado?.toDouble()
                    d.BaseDocEntry = nota.docEntry
                    d.BaseDocLine = f.linha
                    d.BaseDocType = DocumentTypes.oInvoices.value
                })
            }
        }
    }

    /**
     * Lancamento oposto de HOJE para um ganho de sobra / perda de spread da R-RED (o Cancel do lancamento lanca na
     * data do original, que pode estar em periodo fechado; conferido em HMG). Ref1 = NF, Ref2 = lancamento
     * estornado e memo "Estorno lanc": e assim que PlanoApropriacao e a redutora o reconhecem depois.
     */
    internal fun estornoExtra(nota: Invoice, extra: ExtraPlano, hoje: String): JournalEntry {
        val original = lancamentos.getById(extra.transId.toString()).tryGetValue<JournalEntry>()
        val linhas = original.journalEntryLines
        val conciliada = linhas.firstOrNull { it.Line_ID == extra.linha }
        val valorConciliada = conciliada?.let { BigDecimal.valueOf(if (extra.credito) it.Credit else it.debit) }
        if (linhas.size != 2 || conciliada == null || conciliada.ShortName != nota.CardCode ||
            valorConciliada == null || dinheiro(valorConciliada).compareTo(dinheiro(extra.valor.abs())) != 0)
            throw IllegalStateException("O lançamento ${extra.transId} (${extra.tipo}) da apropriação não está no formato esperado; " +
                "a devolução é feita manualmente.")
        return JournalEntry(linhas.map { l ->
            JournalEntryLines(l.AccountCode, l.Credit, l.debit, l.getBPLID(), l.costingCode, l.costingCode2).also {
                it.ShortName = l.ShortName?.takeIf { s -> s.isNotBlank() && s != l.AccountCode }
            }
        }, "Estorno lanc ${extra.transId} NF ${nota.docNum} devolucao".take(50)).also {
            it.TransactionCode = TransactionCodeTypes.AROU.toString()
            it.Reference = nota.docNum
            it.Reference2 = extra.transId.toString()
            it.ReferenceDate = hoje
            it.taxDate = hoje
            it.DueDate = hoje
        }
    }

    /** Mesma marca que o schedule estorno() deixa nas devolucoes que ele processou. */
    private fun marcarDevolucaoConcluida(devolucao: Invoice) =
        creditNotesService.update("{ \"U_conciliar_automatico\" : \"0\"}", devolucao.docEntry.toString())

    private fun garantirNotaDevolucaoConciliadas(nota: Invoice, devolucao: Invoice) {
        if (reconciliacoes.reconciliacaoEntre(devolucao.docEntry!!, DocumentTypes.oCreditNotes.value,
                nota.docEntry!!, DocumentTypes.oInvoices.value).isNotEmpty())
            return
        // o SAP costuma conciliar a devolucao copiada com a nota sozinho; se nao fez, concilia aqui pelos
        // saldos em aberto (parcial e segunda devolucao nao fecham pelo total da nota)
        conciliacao.conciliarNotaDevolucao(nota.docEntry!!, devolucao.docEntry!!)
    }

    private fun devolucaoDaOperacao(operacao: String): DevolucaoGravada? {
        val achadas = creditNotesService.get(Filter(Predicate("U_operacao_portal", operacao, Condicao.EQUAL)))
            .tryGetValues<Invoice>()
            .filter { it.Cancelled != Cancelled.tYES }
        if (achadas.size > 1)
            throw IllegalStateException("Mais de uma devolução gravada para a operação $operacao; confira no SAP")
        return achadas.firstOrNull()?.let {
            val lida = creditNotesService.getById(it.docEntry!!)
            DevolucaoGravada(lida.tryGetValue<Invoice>(), lida.tryGetValue<MarcaDevolucao>().U_conciliar_automatico == "0")
        }
    }
}
