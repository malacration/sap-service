package br.andrew.sap.schedules.futura

import br.andrew.sap.services.rastreio.CarimboPortal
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
import br.andrew.sap.services.comercial.ListaCorrecaoPendencias
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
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
import java.util.concurrent.ConcurrentHashMap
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
    /** Lista fixa da "Correcao de pendencias": obrigatoria, sem ela a aplicacao nao sobe. */
    val listaCorrecao : ListaCorrecaoPendencias,
    @Value("\${venda-futura.filiais:-2}") val filiais : List<Int>,
    @Value("\${venda-futura.adiantamento-item}") val itemConciliacaoVendaFutura : String,
    @Value("\${venda-futura.utilizacao.baixa:79}") val utilizacaoBaixa : Int,
    @Value("\${venda-futura.conta-controle}") val contaControleRedutoraPassivo : String) {

    val logger: Logger = LoggerFactory.getLogger(ReclassificacaoEntregaVendaFuturaSchedule::class.java)

    // propriedade (nao construtor) para nao mudar quem monta o schedule a mao nos testes
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var conciliacaoDevolucao: br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService? = null

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var apropriacaoDevolucao: ApropriacaoDevolucaoService? = null

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var desfazSaldo: br.andrew.sap.services.comercial.devolucao.v2.DesfazSaldoReapropriadoService? = null

    /** Devolucoes de contrato da lista ja avisadas: elas voltam a cada 10 minutos. */
    private val avisadas = ConcurrentHashMap.newKeySet<Int>()

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var estornoNotaCancelada: br.andrew.sap.services.comercial.EstornoNotaCanceladaVendaFuturaService? = null

    companion object {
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
        // Todas as paginas antes de processar: a nota conciliada sai do filtro e deslocaria a pagina seguinte.
        inoviceService.getAll(Invoice::class.java, entregasFilter).forEach { invoice ->
            try {
                reclassificar(invoice)
            } catch (e: Exception) {
                logger.error("Erro ao reclassificar a entrega NF ${invoice.docNum} do contrato [${invoice.U_venda_futura}]", e)
            }
        }
        // NF cancelada no SAP deixa o VFET ativo (perna solta no cliente): estorna aqui
        try {
            estornoNotaCancelada?.estornarPendentes(filiais, listaCorrecao::contemContrato)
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
        hoje: LocalDate = CarimboPortal.hoje()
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
     * cria outro VFDV: a marca permanece pendente e a proxima tentativa reutiliza o lancamento.
     */
    private fun operacaoReapropriacao(devolucao: Invoice) = "SAP-ORIN-${devolucao.docEntry}"

    /** Apropriacao do saldo que sobrou de OUTRA devolucao (SAP ou portal): tem operacao e nao e a desta ORIN. */
    private fun saldoDeOutraDevolucao(apropriacao: Invoice, devolucao: Invoice) =
        !apropriacao.U_operacao_portal.isNullOrBlank() && apropriacao.U_operacao_portal != operacaoReapropriacao(devolucao)

    /**
     * Cancela as apropriacoes de saldo de devolucoes anteriores antes do VFDV desta. Devolve, por nota, os
     * adiantamentos liberados. Parou depois daqui: a nota fica sem apropriacao e a proxima execucao segue o caminho
     * normal (VFDV contra a redutora e reapropriacao do saldo); ate la a ORIN sem VFDV impede o outro schedule.
     */
    private fun desfazerSaldosAnteriores(devolucao: Invoice, bases: List<Int>, verificar: () -> Unit): Map<Int, List<Int>> {
        val ativas = bases.distinct().associateWith { estornoService.apropriacoes(listOf(it)) }
        val comSaldo = ativas.filterValues { lista -> lista.any { saldoDeOutraDevolucao(it, devolucao) } }.keys
        if (comSaldo.isEmpty()) return mapOf()
        check(ativas.values.flatten().none { it.U_operacao_portal.isNullOrBlank() }) {
            "A devolucao ${devolucao.docNum} tem notas com apropriacao original e com saldo reapropriado; resolva no SAP"
        }
        val servico = checkNotNull(desfazSaldo) { "Servico que desfaz o saldo reapropriado indisponivel" }
        val conciliacao = checkNotNull(conciliacaoDevolucao) { "Servico de conciliacao da devolucao indisponivel" }
        return comSaldo.associateWith { base ->
            servico.desfazer(base, conciliacao.reclassificacaoComLegado(inoviceService.getById(base).tryGetValue<Invoice>()), verificar)
        }
    }

    private fun conciliarDevolucaoEntrega(devolucao: Invoice, bases: List<Int>, liberados: Map<Int, List<Int>>, verificar: () -> Unit) {
        bases.distinct().forEach { base ->
            val ativas = estornoService.apropriacoes(listOf(base))
            val reapropriacao = ativas.firstOrNull { it.U_operacao_portal == operacaoReapropriacao(devolucao) }
            if (ativas.any { it.U_operacao_portal != operacaoReapropriacao(devolucao) }) return@forEach
            val nota = inoviceService.getById(base).tryGetValue<Invoice>()
            val conciliacao = checkNotNull(conciliacaoDevolucao) { "Servico de conciliacao da devolucao indisponivel" }
            val ativa = conciliacao.reclassificacaoComLegado(nota)
            if (reapropriacao == null) {
                check(!ativa.apropriada) { "A entrega $base tem VFEC ativo sem apropriacao ativa; resolva no SAP" }
                // Do not clear the ORIN flag on failure: the next locked run reuses the VFDV and retries.
                conciliacao.conciliar(base, ativa.transId)
            }
            val apropriacao = checkNotNull(apropriacaoDevolucao) { "Servico de apropriacao do saldo devolvido indisponivel" }
            val resultado = apropriacao.fecharRedutora(
                nota, ativa.transId, operacaoReapropriacao(devolucao), liberados[base].orEmpty(), devolucao.docNum.orEmpty(),
                { ativa.codigo }, verificar
            )
            resultado.avisos.forEach { logger.warn("Devolucao NF {}: {}", devolucao.docNum, it) }
        }
    }

    /** Trava do contrato: obrigatoria, sem ela a aplicacao nao sobe. */
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var trava: br.andrew.sap.services.comercial.TravaContratoVendaFutura

    /** A ORIN ainda esta com U_conciliar_automatico = 1? Outra instancia pode ter terminado antes da trava. */
    private fun aindaPendente(devolucao: Invoice): Boolean =
        creditnotesservice.get(Filter(
            Predicate("DocEntry", devolucao.docEntry ?: -1, Condicao.EQUAL),
            Predicate("U_conciliar_automatico", '1', Condicao.EQUAL),
        )).tryGetValues<Invoice>().isNotEmpty()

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

    /**
     * A entrega sacou o adiantamento na propria nota (total zero) e a ORIN devolveu o saque (RIN9): o SAP ja liberou o
     * adiantamento e nao houve VFET, entao nao ha VFDV a lancar (caso real: contrato 745, NF 77010, devolucao 3231).
     * So vale com as duas pontas zeradas e sem reclassificacao ativa; qualquer outra combinacao segue o caminho normal.
     */
    private fun saqueDiretoDevolvido(devolucao: Invoice, bases: List<Int>): Boolean {
        if (devolucao.DocTotal?.toBigDecimalOrNull()?.signum() != 0) return false
        val linhas = odbc.consultar(SqlResource.carregar("odbc/devolucao-saque-direto.sql"),
            mapOf("devolucao" to devolucao.docEntry!!), 100).rows
        fun valor(linha: Map<String, Any?>, campo: String) =
            requireNotNull(linha[campo]) { "Saque da devolucao sem $campo" }.toString().toBigDecimal()
        return linhas.map { valor(it, "Nota").intValueExact() }.toSet() == bases.toSet() && linhas.all {
            valor(it, "TotalNota").signum() == 0 && valor(it, "TotalDevolucao").signum() == 0 &&
                valor(it, "SaqueNota").signum() > 0 && valor(it, "SaqueDevolvido").signum() > 0 &&
                valor(it, "Reclassificacoes").signum() == 0
        }
    }

    private fun estornarReclassificacao(devolucao: Invoice, bases: List<Int>, verificar: () -> Unit) {
        exigirReclassificacaoAtiva(bases)
        val liberados = desfazerSaldosAnteriores(devolucao, bases, verificar)
        val temApropriacaoOriginal = bases.any { base ->
            estornoService.apropriacoes(listOf(base)).any { it.U_operacao_portal != operacaoReapropriacao(devolucao) }
        }
        verificar()
        // A schedule-created remainder appropriation is not an original appropriation to reverse.
        // The stable operation marker makes retries keep the unappropriated-return VFDV path.
        estornoService.estornar(devolucao, bases, semApropriacao = !temApropriacaoOriginal)
        conciliarDevolucaoEntrega(devolucao, bases, liberados, verificar)
        // Marca as entregas como devolvidas: sem isso o schedule do VFEC apropriaria o total da
        // nota (adiantamento consumido pela mercadoria que voltou) e a baixa com spread a aceitaria.
        // Antes da ORIN ir para 0: se falhar, a devolucao e tentada de novo (o VFDV e reaproveitado).
        bases.distinct().forEach { base ->
            verificar()
            inoviceService.update("{ \"U_vf_estornada\" : \"1\"}", base.toString())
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
                val docEntry = devolucao.docEntry ?: throw IllegalStateException("Devolucao sem DocEntry")
                // pela nota tambem: devolucao posterior ao levantamento, ate com o contrato trocado no SAP
                if (listaCorrecao.contemDevolucao(docEntry) || devolucao.U_venda_futura?.let { listaCorrecao.contemContrato(it) } == true ||
                    devolucao.DocumentLines.any { l -> l.BaseType == 13 && l.BaseEntry?.let { listaCorrecao.contemNota(it) } == true }) {
                    if (avisadas.add(docEntry)) logger.warn("Devolucao NF {}: contrato [{}] na lista da Correcao de pendencias; " +
                        "estorno automatico nao feito", devolucao.docNum, devolucao.U_venda_futura)
                    return@forEach
                }
                // Sob a trava do contrato e relendo a marca dentro dela: duas instancias podiam pegar a mesma ORIN
                // com U_conciliar_automatico = 1 e lancar dois VFDV (a busca do VFDV pela Reference nao e atomica).
                // Contrato ocupado (devolucao do portal, outra instancia) fica para a proxima execucao.
                val contrato = checkNotNull(devolucao.U_venda_futura) { "Devolucao sem contrato" }
                trava.executar(contrato) { verificar ->
                    if (!aindaPendente(devolucao)) return@executar
                    if(!devolucao.DocumentLines.any {
                        it.BaseType != 13 ||
                        it.Usage == utilizacaoBaixa ||
                        it.ItemCode == this.itemConciliacaoVendaFutura}
                    ) {
                        val bases = estornoService.baseInvoiceEntriesFromDevolucao(devolucao)
                        if (saqueDiretoDevolvido(devolucao, bases))
                            logger.info("Devolucao NF {}: a entrega sacou o adiantamento direto e a devolucao o devolveu; nada a estornar", devolucao.docNum)
                        else estornarReclassificacao(devolucao, bases, verificar)
                    }
                    verificar()
                    creditnotesservice.update("{ \"U_conciliar_automatico\" : \"0\"}",devolucao.docEntry.toString())
                }
            } catch (e: br.andrew.sap.services.comercial.ContratoOcupadoException) {
                logger.info("Devolucao NF ${devolucao.docNum}: contrato ${devolucao.U_venda_futura} ocupado; tenta na proxima execucao")
            } catch (e: Exception) {
                logger.error("Erro ao estornar a devolucao NF ${devolucao.docNum} do contrato [${devolucao.U_venda_futura}]", e)
            }
        }
    }
}
