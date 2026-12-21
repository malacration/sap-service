package br.andrew.sap.schedules.futura

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import br.andrew.sap.model.sap.documents.base.DocumentLines


@Component
@Profile("!test")
@ConditionalOnProperty(value = ["venda-futura.conta-controle"], matchIfMissing = false)
class ReclassificacaoEntregaVendaFuturaSchedule(
    protected val authService: AuthService,
    val bankplus : BankPlusService,
    val batchService: BatchService,
    val journalEntriesService : JournalEntriesService,
    val creditnotesservice : CreditNotesService,
    val internalReconciliationsService: InternalReconciliationsService,
    val inoviceService : InvoiceService,
    val adiantamentoService : DownPaymentService,
    val estornoService : EstornoReclassificacaoVendaFuturaService,
    val odbc : OdbcClient,
    @Value("\${venda-futura.filiais:-2}") val filiais : List<Int>,
    @Value("\${venda-futura.adiantamento-item}") val itemConciliacaoVendaFutura : String,
    @Value("\${venda-futura.utilizacao.baixa:79}") val utilizacaoBaixa : Int,
    @Value("\${venda-futura.conta-controle}") val contaControleRedutoraPassivo : String) {

    val logger: Logger = LoggerFactory.getLogger(ReclassificacaoEntregaVendaFuturaSchedule::class.java)

    // propriedade (nao construtor) para nao mudar quem monta o schedule a mao nos testes
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var conciliacaoDevolucao: br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService? = null

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var estornoNotaCancelada: br.andrew.sap.services.comercial.EstornoNotaCanceladaVendaFuturaService? = null

    companion object {
        val ZONA_VENCIMENTO: ZoneId = ZoneId.of("America/Porto_Velho")

        /**
         * Ultimo boleto (yyyy-MM-dd, com ou sem hora) limitado por baixo em [hoje]: futuro e mantido,
         * passado vira hoje, sem boleto (null) vence hoje. Sempre retorna uma data:
         * DueDate = max(ultimo boleto ?: hoje, hoje).
         */
        internal fun vencimentoReclassificacao(ultimoBoleto: String?, hoje: LocalDate): String =
            maxOf(ultimoBoleto?.let { LocalDate.parse(it.take(10)) } ?: hoje, hoje).toString()
    }


    @Scheduled(fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    fun execute() {
        val entregasFilter = Filter(
            Predicate("U_venda_futura",0,Condicao.GREAT),
            Predicate("DocDate", "2024-11-05", Condicao.GREAT),
            Predicate("U_entrega_vf", "1", Condicao.EQUAL),
            Predicate("U_conciliar_automatico", "1", Condicao.EQUAL),
            Predicate("DocumentStatus",DocumentStatus.bost_Open,Condicao.EQUAL),
            Predicate("BPL_IDAssignedToInvoice", filiais, Condicao.IN),
        )
        // try por nota: uma entrega que falha (inclusive barrada pela SBO_SP_VALIDACAO_VENDA_FUTURA)
        // nao pode impedir as demais de serem reclassificadas.
        inoviceService.get(entregasFilter).tryGetValues<Invoice>().forEach { invoice ->
            try {
                reclassificar(invoice)
            } catch (e: Exception) {
                logger.error("Erro ao reclassificar a entrega NF ${invoice.docNum} do contrato [${invoice.U_venda_futura}]", e)
            }
        }
        // NF cancelada no SAP deixa o VFET ativo (perna solta no cliente): estorna aqui
        try {
            estornoNotaCancelada?.estornarPendentes(filiais)
        } catch (e: Exception) {
            logger.error("Erro ao estornar reclassificacoes de notas canceladas", e)
        }
    }

    private fun reclassificar(invoice: Invoice) {
        val decisao = DecisaoReclassificacao.de(reclassificacoesAtivas(invoice))
        val journalEntrie = when (decisao) {
            is DecisaoReclassificacao.Pular -> {
                logger.warn("Entrega NF ${invoice.docNum} do contrato [${invoice.U_venda_futura}] aberta, mas ja " +
                    "reclassificada e conciliada no lancamento ${decisao.transId}. Nao sera reclassificada de novo.")
                return
            }
            is DecisaoReclassificacao.Reutilizar ->
                journalEntriesService.getById(decisao.transId).tryGetValue<JournalEntry>()
            DecisaoReclassificacao.Criar ->
                journalEntriesService.save(novaReclassificacao(invoice)).tryGetValue<JournalEntry>()
        }
        internalReconciliationsService.save(
            InternalReconciliationsBuilder(invoice,journalEntrie).build()
        )
    }

    private fun reclassificacoesAtivas(invoice: Invoice): List<ReclassificacaoAtiva> {
        val params = mapOf(
            "referencia" to (invoice.docNum ?: throw Exception("Nota sem DocNum")),
            "memo" to memoReclassificacaoEntrega(invoice),
        )
        return odbc.consultar(SqlResource.carregar("odbc/reclassificacao-entrega-ativa.sql"), params, 100).rows.map {
            ReclassificacaoAtiva(it["TransId"].toString().toBigDecimal().intValueExact(), it["TransCode"].toString())
        }
    }

    /**
     * Vence junto com o ultimo boleto do contrato, nao no dia da entrega: a linha a debito fica em
     * aberto no parceiro ate a apropriacao, e com o vencimento do dia o cliente aparecia vencido
     * sem estar. Contrato sem boleto (sem entrada, ou todos devolvidos) vence hoje,
     * igual ao comportamento anterior ao PR. O lancamento (cabecalho e as duas linhas) sempre tem DueDate.
     *
     * O vencimento nunca fica no passado: se o ultimo boleto ja venceu, usa-se hoje (fuso de Porto Velho).
     * Com data passada a ClienteEmAtrasoRegra (DueDate <= hoje-3 e saldo devedor > 0) marcaria o cliente
     * como inadimplente. Ver [vencimentoReclassificacao], a regra de data isolada para teste.
     */
    internal fun novaReclassificacao(
        invoice: Invoice,
        hoje: LocalDate = LocalDate.now(ZONA_VENCIMENTO)
    ): JournalEntry {
        val vencimento = vencimentoReclassificacao(
            adiantamentoService.getLastInstallment(
                invoice.U_venda_futura ?: throw Exception("Entrega sem contrato de venda futura")),
            hoje)
        val filial = invoice.getBPL_IDAssignedToInvoice()
        val docTotal = invoice.DocTotal?.toDoubleOrNull() ?: throw Exception("valor Documento nao e valido")
        val cred = JournalEntryLines(
            invoice.controlAccount?: throw Exception("Lancamento sem conta controle"),
            0.0,docTotal,
            filial.toIntOrNull() ?: throw Exception("Lancamento sem filial")).also {
            it.ShortName = invoice.CardCode
        }
        val deb = JournalEntryLines(contaControleRedutoraPassivo,docTotal,0.0,filial.toIntOrNull() ?: throw Exception("Lancamento sem filial")).also {
            it.ShortName = invoice.CardCode
        }
        return JournalEntry(listOf(cred,deb),memoReclassificacaoEntrega(invoice)).also {
            it.TransactionCode = TransactionCodeTypes.VFET.toString()
            it.Reference = invoice.docNum
            it.DueDate = vencimento
            it.journalEntryLines.forEach { linha -> linha.DueDate = vencimento }
        }
    }

    /**
     * Devolucao de entrega nao apropriada: concilia nota + VFDV(s) x VFET pelos saldos em aberto. Antes
     * so o VFDV era lancado e a nota ficava com saldo vencido no cliente (contrato 658). Falha aqui nao
     * reprocessa a devolucao (o VFDV ja existe): fica no log e no diagnostico
     * GET /diagnostico-venda-futura/devolucoes-entrega-pendentes.
     */
    private fun conciliarDevolucaoEntrega(devolucao: Invoice, bases: List<Int>) {
        bases.distinct().forEach { base ->
            try {
                if (estornoService.apropriacoes(listOf(base)).isNotEmpty())
                    return@forEach
                val nota = inoviceService.getById(base).tryGetValue<Invoice>()
                val conciliacao = conciliacaoDevolucao ?: return@forEach
                conciliacao.conciliar(base, conciliacao.vfetAtivo(nota))
            } catch (e: Exception) {
                logger.warn("Devolucao NF ${devolucao.docNum}: nao foi possivel conciliar a entrega $base com a reclassificacao. ${e.message}")
            }
        }
    }

    /**
     * Sem apropriacao ativa, o VFDV credita a redutora do cliente contra o VFET da entrega. Exige um VFET
     * ativo e unico ANTES de lancar: a sanitizacao estorna o VFET e o VFEC juntos, e sem esta checagem a
     * devolucao de uma entrega sanitizada (ou nunca reclassificada) postaria um VFDV sem contrapartida.
     * Falha = a ORIN fica com U_conciliar_automatico = 1 e aparece no log a cada execucao.
     */
    internal fun exigirReclassificacaoAtiva(bases: List<Int>) {
        val conciliacao = conciliacaoDevolucao ?: return
        if (estornoService.apropriacoes(bases).isNotEmpty()) return
        bases.distinct().forEach { base ->
            val ativa = conciliacao.reclassificacaoComLegado(inoviceService.getById(base).tryGetValue<Invoice>())
            check(!ativa.apropriada) { "A entrega $base tem VFEC ativo sem apropriacao ativa; resolva no SAP" }
        }
    }

    @Scheduled(fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    fun estorno() {
        val filter = Filter(
            Predicate("U_venda_futura",0,Condicao.GREAT),
            Predicate("U_conciliar_automatico",'1',Condicao.EQUAL),
            Predicate("DocDate", "2024-11-05", Condicao.GREAT)
        )

        // try por devolucao: a que falha fica com U_conciliar_automatico = 1 e e tentada de novo na
        // proxima execucao, sem travar as demais.
        // Le todas as paginas antes de processar: as ORINs do portal sao puladas sem zerar a marca e, lendo
        // so a primeira pagina, podiam ocupa-la para sempre e deixar as devolucoes manuais sem estorno.
        creditnotesservice.getAllNextBy(creditnotesservice.get(filter), Invoice::class.java).forEach { devolucao ->
            // Devolucao do portal: a ORIN entra com U_conciliar_automatico = 1 so porque a TN 88 recusa 0
            // na inclusao. O VFDV, as conciliacoes e a volta para 0 sao da propria operacao, que pode
            // estar no meio (ou ser repetida); estornar aqui lancaria um segundo VFDV.
            if (!devolucao.U_operacao_portal.isNullOrBlank())
                return@forEach
            try {
                if(!devolucao.DocumentLines.any {
                    it.BaseType != 13 ||
                    it.Usage == utilizacaoBaixa ||
                    it.ItemCode == this.itemConciliacaoVendaFutura}
                ) {
                    val bases = estornoService.baseInvoiceEntriesFromDevolucao(devolucao)
                    exigirReclassificacaoAtiva(bases)
                    estornoService.estornar(devolucao, bases)
                    conciliarDevolucaoEntrega(devolucao, bases)
                }
                creditnotesservice.update("{ \"U_conciliar_automatico\" : \"0\"}",devolucao.docEntry.toString())
            } catch (e: Exception) {
                logger.error("Erro ao estornar a devolucao NF ${devolucao.docNum} do contrato [${devolucao.U_venda_futura}]", e)
            }
        }
    }
}