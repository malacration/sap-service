package br.andrew.sap.services.documents

import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.bank.Payment
import br.andrew.sap.model.bank.PaymentInvoice
import br.andrew.sap.model.comercial.PixRequestAdiantamento
import br.andrew.sap.model.dto.InstallmentPixConsulta
import br.andrew.sap.model.sap.documents.base.PixControleData
import br.andrew.sap.model.payment.HandlePaymentTermsLines
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.self.vendafutura.BoletoVf
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.uzzipay.builder.RequestPixDueDateSemContaBuilder
import JournalEntry
import JournalEntryLines
import br.andrew.sap.schedules.futura.Soma
import br.andrew.sap.services.rastreio.TipoCarimbo
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.bank.IncomingPaymentService
import br.andrew.sap.services.comercial.ConferenciaPixAdiantamento
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.abstracts.sapSemResposta
import br.andrew.sap.services.bank.PaymentTermsTypesService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import br.andrew.sap.services.comercial.operacao.AndamentoOperacao
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.RestTemplate
import java.time.OffsetDateTime
import br.andrew.sap.model.exceptions.SapGenericException
import java.math.BigDecimal
import java.time.LocalDate

@Service
class DownPaymentService(env: SapEnvrioment,
                         val sqlQueriesService: SqlQueriesService,
                         private val orderService: OrdersService,
                         private val paymentService : PaymentTermsTypesService,
                         private val bankplus : BankPlusService,
                         private val incomingPaymentService: IncomingPaymentService,
                         private val creditNotesService: CreditNotesService,
                         private val batchService: BatchService,
                         private val journalEntriesService: JournalEntriesService,
                         private val pixService: DynamicPixQrCodeService,
                         private val businessPartnersService: BusinessPartnersService,
                         @Value("\${venda-futura.adiantamento-item:none}") val vfItemAdiantamento : String,
                         @Value("\${venda-futura.adiantamento-utilizacao}") val vfUtilizacao : Int,
                         @Value("\${adiantamento-vf.formaPagamento:none}") vfFormaPagamento : String,
                         restTemplate: RestTemplate,
                         authService: AuthService,
                         @Value("\${venda-futura.boleto-automatico:false}") val boletoAutomatico: Boolean = false,
) : EntitiesService<Document>(env, restTemplate, authService) {

    @Autowired
    lateinit var odbc: br.andrew.sap.services.odbc.OdbcClient

    val vfFormaPagamento: String? = if(vfFormaPagamento == "none")  null else vfFormaPagamento

    val logger: Logger = LoggerFactory.getLogger(DownPaymentService::class.java)

    override val carimbo = TipoCarimbo.DOCUMENTO

    override fun path(): String {
        return "/b1s/v1/DownPayments"
    }

    fun adiantamentosVendaFuturaSave(contrato: Contrato, paymentInfo: PaymentDueDates, pedido: Document? = null): Document {
        val adiantamento = adiantamentosVendaFuturaWithoutSave(contrato,paymentInfo,pedido)
        adiantamento.journalMemo = textoEmissao(contrato)
        adiantamento.comments = adiantamento.journalMemo
        return save(adiantamento).tryGetValue<Document>()
    }

    /**
     * Monta a devolução (CreditNotes) de um adiantamento de venda futura.
     * Quando a linha do adiantamento original não possui utilização, usa a
     * utilização configurada em [vfUtilizacao] ([venda-futura.adiantamento-utilizacao]).
     */
    fun devolucaoAdiantamentoVendaFutura(adiantamento: Document): CreditNotes {
        return CreditNotes(adiantamento).also { aplicaUtilizacaoDevolucao(it) }
    }

    private fun aplicaUtilizacaoDevolucao(devolucao: CreditNotes) {
        devolucao.DocumentLines.forEach { linha ->
            if (linha.Usage == null)
                linha.Usage = vfUtilizacao
        }
    }

    /**
     * Condicao e forma vem do pedido de origem, as mesmas que a minuta mostra. Sem isso o SAP
     * preenchia com as do cadastro do cliente. A condicao nao divide nem muda o vencimento do
     * adiantamento (sempre uma parcela, vencimento enviado), entao fica so como registro.
     */
    fun adiantamentosVendaFuturaWithoutSave(contrato: Contrato, paymentInfo: PaymentDueDates, pedido: Document? = null): Document {
        val origem: Document? = pedido ?: buscaPedidoOrigem(contrato)?.tryGetValue<OrderSales>()
        if(vfItemAdiantamento == "none")
            throw Exception("O parâmetro [venda-futura.adiantamento-item] não pode ser $vfItemAdiantamento")
        val linhas = listOf(Product(vfItemAdiantamento,paymentInfo.value.toString(),"1",vfUtilizacao))
        val adiantamento = DownPayment(
            contrato.U_cardCode,
            paymentInfo.dueDate.toString(),
            linhas,
            contrato.U_filial.toString())
        //pedido sem condicao: a do contrato, para o SAP nao preencher com a do cadastro do cliente
        adiantamento.paymentGroupCode = origem?.paymentGroupCode ?: contrato.U_condicaoPagamento
        //pedido sem forma: cai na configurada, e sem ela o SAP usa a do cadastro do cliente
        adiantamento.paymentMethod = origem?.paymentMethod?.takeIf { it.isNotBlank() } ?: vfFormaPagamento
        adiantamento.U_venda_futura = contrato.DocEntry;
        adiantamento.salesPersonCode = contrato.U_vendedor
        return adiantamento
    }

    /**
     * So a recusa do SAP cai no fallback (nulo): SapGenericException (4xx convertido por getById) e
     * RestClientResponseException (status HTTP de erro). Sem resposta ([sapSemResposta]) o pedido pode ter outra condicao e
     * outra forma: para aqui, antes de gravar, e a proxima tentativa le de novo. RestClientException generica segue adiante: o RestTemplate
     * desserializa o corpo dentro de getById e um 200 com JSON invalido vira RestClientException, que
     * deve propagar. Nunca captura Error/Throwable.
     */
    private fun buscaPedidoOrigem(contrato: Contrato): OData? {
        return try {
            orderService.getById(contrato.U_orderDocEntry)
        } catch (e: SapGenericException) {
            logFallbackPedido(contrato, e)
            null
        } catch (e: RestClientResponseException) {
            if (sapSemResposta(e)) throw pedidoSemResposta(contrato, e)
            logFallbackPedido(contrato, e)
            null
        } catch (e: RestClientException) {
            throw if (sapSemResposta(e)) pedidoSemResposta(contrato, e) else e
        }
    }

    /** Sem a causa encadeada: a troca leria a falha desta leitura como gravacao de resultado incerto, e nada foi enviado. */
    private fun pedidoSemResposta(contrato: Contrato, e: Exception): OperacaoNaoGravadaException {
        logger.warn("Pedido de origem nao lido por falta de resposta do SAP; adiantamento nao montado. contrato={}, pedido={}",
            contrato.DocEntry, contrato.U_orderDocEntry, e)
        return OperacaoNaoGravadaException("O SAP não respondeu ao ler o pedido de origem do contrato ${contrato.DocEntry}. " +
            "Nenhum adiantamento foi emitido; tente novamente em instantes.")
    }

    private fun logFallbackPedido(contrato: Contrato, e: Exception) {
        logger.warn(
            "Nao foi possivel buscar o pedido de origem do adiantamento; usando condicao do contrato e forma configurada. contrato={}, pedido={}, erro={}",
            contrato.DocEntry,
            contrato.U_orderDocEntry,
            e.message
        )
    }

    /**
     * Vencimento (yyyy-MM-dd) do ultimo boleto valido do contrato; nulo quando nao ha nenhum.
     * Ignora o cancelado (Cancelled == tYES) e o devolvido: o estorno de PIX expirado devolve
     * sem desligar do contrato.
     * A consulta percorre todas as paginas, inclusive quando a primeira so tem titulos invalidos.
     */
    fun getLastInstallment(contratoId: Int): String? {
        return getByContratoVendaFutura(contratoId, OrderBy("DocDueDate",Order.DESC))
            .filter { it.Cancelled != br.andrew.sap.model.enums.Cancelled.tYES }
            .firstOrNull { !foiDevolvido(it.docEntry ?: return@firstOrNull false) }
            ?.DocDueDate?.take(10)
    }

    private fun foiDevolvido(docEntry: Int): Boolean =
        (sqlQueriesService.execute("devolucao-adiantamento.sql", Parameter("docEntry", docEntry))
            ?.tryGetValues<DocEntry>() ?: listOf()).isNotEmpty()

    fun getByContratoVendaFutura(id: Int, orderBy : OrderBy = OrderBy()): List<Document> {
        val filter = Filter(
            Predicate("U_venda_futura",id,Condicao.EQUAL)
        )
        return getAllNextBy(get(filter,orderBy), Document::class.java)
    }

    fun getByContratoVendaFuturaStatus(id: Int, jurosMoraPercent: Double = 0.0): List<BoletoVf> {
        val parametros = listOf(Parameter("idVendaFutura",id),)
        val statusPorDocEntry = lerStatusBoletos(parametros)
            .filter { it.DocEntry != null }
            .associateBy { it.DocEntry }

        return getByContratoVendaFutura(id, OrderBy("DocDueDate", Order.ASC))
            .flatMap { document ->
                val downPayment = document.docEntry
                    ?.let { getById(it).tryGetValue<DownPayment>() }
                    ?: document
                val status = statusPorDocEntry[downPayment.docEntry]
                val installments = downPayment.documentInstallments.orEmpty()
                val boletos = if(installments.isEmpty()) {
                    listOf(BoletoVf.from(downPayment, devolucao = status?.devolucao, jurosMoraPercent = jurosMoraPercent))
                } else {
                    installments.map { BoletoVf.from(downPayment, it, status?.devolucao, jurosMoraPercent) }
                }
                // status e do ODPI: com mais de uma parcela (DPI6) todas herdam o mesmo valor recebido
                boletos.onEach {
                    it.recebimento = status?.recebimento
                    it.aplicaPagamento(status)
                }
            }
    }

    // Pagina sem corpo (2xx vazio) encerra a leitura mantendo as linhas ja lidas; erros HTTP/parse continuam subindo.
    private fun lerStatusBoletos(parametros: List<Parameter>): List<BoletoVf> {
        val linhas = mutableListOf<BoletoVf>()
        var pagina = sqlQueriesService.execute("boletos-status.sql", parametros)
        while (pagina != null) {
            val atual = pagina.tryGetNextValues<BoletoVf>()
            linhas.addAll(atual.content)
            pagina = if (atual.hasNext()) sqlQueriesService.nextLink(atual.nextLink) else null
        }
        return linhas
    }

    /** [apenas]: so estes adiantamentos (os validos do contrato); nulo = todos. */
    fun getOurNumbersByContratoVendaFutura(id: Int, apenas: Set<Int>? = null): List<String> {
        return getByContratoVendaFutura(id)
            .filter { apenas == null || it.docEntry in apenas }
            .flatMap { adiantamento ->
                val docEntry = adiantamento.docEntry ?: return@flatMap listOf()
                try {
                    bankplus.getBoletosBy(
                        adiantamento.getBPL_IDAssignedToInvoice(),
                        docEntry.toString(),
                        OrigemBoletoEnum.adiantamento
                    )
                } catch (e: Exception) {
                    logger.warn(
                        "Nao foi possivel buscar numero do boleto no BankPlus. contrato={}, adiantamento={}",
                        id,
                        docEntry,
                        e
                    )
                    listOf()
                }
            }
            .mapNotNull { it.nossoNumero }
            .filter { it.isNotBlank() }
            .distinct()
    }

    fun createPixByContratoVendaFutura(id: Int, jurosMoraPercent: Double = 0.0): List<BoletoVf> {
        val cobrados = getByContratoVendaFutura(id)
            .filter {
                it.DocumentStatus == DocumentStatus.bost_Open &&
                    it.Cancelled != br.andrew.sap.model.enums.Cancelled.tYES
            }
            .flatMap { document ->
                val docEntry = document.docEntry
                    ?: throw Exception("Adiantamento do contrato $id sem DocEntry")
                val downPayment = getById(docEntry).tryGetValue<DownPayment>()
                createPix(downPayment, listOf(), jurosMoraPercent)
                    .filter { it.valorEmAberto != null }.map { (docEntry to it.InstallmentId) to it }
            }.toMap()
        return getByContratoVendaFuturaStatus(id, jurosMoraPercent).onEach { boleto ->
            // o valor do PIX que acabou de sair, nao o do titulo
            cobrados[boleto.DocEntry to boleto.InstallmentId]?.let {
                boleto.JurosValor = it.calcularJurosPix(jurosMoraPercent)
                boleto.ValorTotal = it.valorACobrar().toDouble() + boleto.JurosValor
                boleto.ValorCobradoPix = it.valorCobradoPix()
            }
        }
    }

    /** Parcela paga em parte: o PIX cobra so o que falta. A que ja tem PIX valido nao gera outro e fica como esta. */
    private fun lerValorEmAberto(downPayment: DownPayment, parcelas: List<Int>) {
        val semPix = downPayment.documentInstallments.orEmpty()
            .filter { !it.isPixValido() && (parcelas.isEmpty() || it.InstallmentId in parcelas) }
        if (semPix.isEmpty()) return
        val saldos = odbc.consultar(br.andrew.sap.services.odbc.SqlResource.carregar("odbc/adiantamento-saldo-parcelas.sql"),
            mapOf("adiantamento" to downPayment.docEntry), 1000).rows
            .associate { it["Parcela"].toString().toBigDecimal().intValueExact() to it["Saldo"].toString().toBigDecimal() }
        semPix.forEach {
            it.valorEmAberto = checkNotNull(saldos[it.InstallmentId]) {
                "Não foi possível conferir o saldo do adiantamento Nº ${downPayment.docNum}; o PIX não foi gerado. Tente novamente."
            }
        }
    }

    @Autowired
    lateinit var conferenciaPix: ConferenciaPixAdiantamento

    @Autowired
    lateinit var camposPix: br.andrew.sap.services.uzzipay.PixCamposSap

    fun createPix(
        downPayment: DownPayment,
        parcelas: List<Int> = listOf(),
        jurosMoraPercent: Double = 0.0
    ): List<Installment> {
        if(downPayment.documentInstallments.isNullOrEmpty()) {
            throw Exception(
                "O adiantamento ${downPayment.docEntry} do contrato ${downPayment.U_venda_futura} " +
                    "não possui parcelas no SAP"
            )
        }
        lerValorEmAberto(downPayment, parcelas)
        val partner = businessPartnersService
            .getById("'${downPayment.CardCode}'")
            .tryGetValue<BusinessPartner>()
        val builder = RequestPixDueDateSemContaBuilder(
            partner,
            downPayment,
            parcelas,
            jurosMoraPercent
        )
        val requests = builder.build()
        val parcelasSolicitadas = builder.parcelasSolicitadas()
        if(requests.isEmpty()) {
            return parcelasSolicitadas
        }
        camposPix.exigir()
        val ids = requests.map { it.getInstallmentId() as Int }.toSet()
        val substituidas = parcelasSolicitadas.filter { it.InstallmentId in ids && !it.U_pix_reference.isNullOrBlank() }
        if (substituidas.isNotEmpty()) conferenciaPix.conferirSubstituicao(downPayment, substituidas)
        PixInstallmentUpdater.gerarEGravar(downPayment, requests, pixService::genereateFor, ::updatePixInstallments)
        return parcelasSolicitadas
    }

    fun updatePixInstallments(docEntry: Int, installments: List<Installment>) {
        PixInstallmentUpdater.atualizar(
            this, sqlQueriesService, "down-payment-installment-pix-persistido.sql",
            docEntry, installments, "do adiantamento"
        )
    }

    fun getPixsParaConsultaFinal(agora: String, ultimoDoc: Int, ultimaParcela: Int): List<InstallmentPixConsulta> =
        sqlQueriesService.execute("down-payment-installment-pix-consulta-final.sql",
            listOf(Parameter("now", agora), Parameter("doc", ultimoDoc), Parameter("parcela", ultimaParcela)))
            ?.tryGetValues<InstallmentPixConsulta>().orEmpty().take(5)

    fun getPixsGeradosParaConsulta(dataReferencia: String): List<InstallmentPixConsulta> =
        consultarParcelasPix("down-payment-installment-pix-consulta.sql", dataReferencia)

    data class AdiantamentoPixElegivel(val docEntry: Int, val pedido: Int?)

    fun getPixsElegiveisEstorno(
        agora: OffsetDateTime,
        semReferencia: Boolean,
        docEntry: Int = 0
    ): List<AdiantamentoPixElegivel> =
        odbc.consultar(br.andrew.sap.services.odbc.SqlResource.carregar("odbc/adiantamento-pix-elegivel-estorno.sql"),
            mapOf("docEntry" to docEntry, "agora" to PixControleData.formatar(agora),
                "semReferencia" to if (semReferencia) 1 else 0), 20).rows.map {
            AdiantamentoPixElegivel(it["DocEntry"].toString().toBigDecimal().intValueExact(),
                it["Pedido"]?.toString()?.toBigDecimal()?.intValueExact())
        }

    fun getPixsVencidos(dataReferencia: String): List<InstallmentPixConsulta> =
        consultarParcelasPix("down-payment-installment-pix-expirado.sql", dataReferencia)

    private fun consultarParcelasPix(consulta: String, agora: String): List<InstallmentPixConsulta> =
        sqlQueriesService.getAll<Map<String, Any?>>(consulta, listOf(Parameter("now", agora)))
            .map { InstallmentPixConsulta.lerAdiantamento(it, consulta) }

    fun adiantamentosDoPix(reference: String): List<DownPayment> = sqlQueriesService.execute(
        "down-payment-by-pix-reference.sql",
        listOf(Parameter("reference", reference))
    )?.tryGetValues<DocEntry>()?.map { getBy(it).tryGetValue<DownPayment>() } ?: listOf()

    fun estornarPorDevolucao(
        downPayment: DownPayment,
        motivo: String = "Estorno automatico de adiantamento PIX expirado."
    ): CreditNotes {
        val docEntry = downPayment.docEntry ?: throw Exception("DocEntry do adiantamento não pode ser nulo")
        val devolucaoExistente = sqlQueriesService
            .execute("devolucao-adiantamento.sql", Parameter("docEntry", docEntry))
            ?.tryGetValues<DocEntry>()
            ?.firstOrNull()

        if (devolucaoExistente?.DocEntry != null) {
            return creditNotesService.getById(devolucaoExistente.DocEntry!!).tryGetValue<CreditNotes>()
        }

        val devolucao = CreditNotes(downPayment).also {
            val referencia = downPayment.docNum ?: docEntry.toString()
            it.comments = "$motivo Adiantamento $referencia"
            it.journalMemo = it.comments
            it.U_TX_DocEntryRef = docEntry
            it.U_TX_DocTypeRef = downPayment.docObjectCode?.value
            it.SequenceCode = 1
            aplicaUtilizacaoDevolucao(it)
        }
        return creditNotesService.save(devolucao).tryGetValue<CreditNotes>()
    }

    fun adiantamentosAbertos(invoice : Invoice): List<DownPayment> {
        val exp = Exception("Não foi possível buscar os adiantamentos: a entrega está sem o contrato de venda futura")
        return adiantamentosAbertos(invoice.CardCode,invoice.U_venda_futura?: throw exp)
    }

    fun adiantamentosAbertos(cardCode : String, vendaFutura : Int): List<DownPayment> {
        val adiantamentoFilter = Filter(
            Predicate("U_venda_futura",vendaFutura,Condicao.EQUAL),
            Predicate("CardCode",cardCode,Condicao.EQUAL),
            Predicate("DocumentStatus", DocumentStatus.bost_Close,Condicao.EQUAL),
            //Talvez DownPaymentStatus indique se tem saldo a apropriar ou nao
        )
        return getAll(DownPayment::class.java, adiantamentoFilter)
            .filter { !foiDevolvido(it.docEntry!!) }
            .map{
                val apropriacoes : List<Soma> = sqlQueriesService
                    .execute("adiantamento-apropriado.sql", Parameter("docEntry",it.docEntry!!))
                    ?.tryGetValues<Soma>() ?: listOf(Soma(BigDecimal.ZERO))
                if(apropriacoes.size > 1)
                    throw Exception("Não pode ter mais de uma apropriação para um adiantamento")
                it.apropriado = apropriacoes.firstOrNull()?.soma ?: BigDecimal.ZERO
                it
        }
    }

    /**
     * Total sacado (apropriado) desse adiantamento - ODPI.DpmAppl: o que as notas ativas sacaram (INV9)
     * menos o que as devolucoes ativas devolveram (RIN9). Mesma consulta usada dentro de adiantamentosAbertos, exposta aqui
     * pra quem precisa so do valor (ex.: Mapa de Relacoes, pra saber se sobrou saldo).
     */
    fun valorApropriado(docEntry : Int): BigDecimal {
        return (sqlQueriesService
            .execute("adiantamento-apropriado.sql", Parameter("docEntry", docEntry))
            ?.tryGetValues<Soma>() ?: listOf())
            .firstOrNull()?.soma ?: BigDecimal.ZERO
    }

    /**
     * DocEntry das notas fiscais que sacaram (apropriaram) desse adiantamento - igual
     * a soma calculada em adiantamentosAbertos, mas devolvendo os documentos em vez do
     * total. Usado pelo Mapa de Relacoes.
     */
    fun invoicesApropriados(docEntry : Int): List<Int> {
        return sqlQueriesService
            .execute("adiantamento-apropriado-notas.sql", Parameter("docEntry", docEntry))
            ?.tryGetValues<DocEntry>()
            ?.mapNotNull { it.DocEntry } ?: listOf()
    }

    /**
     * Parcelas de [valor] pela condicao de pagamento do contrato (ou do pedido de origem) a partir de
     * [inicio], com o [DIA_A_MAIS] - a mesma regra de "Gerar adiantamentos" quando o contrato nao tem adiantamento valido.
     * Usada pela troca quando o contrato nao tem adiantamento em aberto para servir de referencia.
     */
    fun vencimentosPelaCondicao(contrato: Contrato, valor: BigDecimal, inicio: LocalDate): List<PaymentDueDates> {
        val condicao = contrato.U_condicaoPagamento
            ?: buscaPedidoOrigem(contrato)?.tryGetValue<OrderSales>()?.paymentGroupCode
            ?: throw IllegalStateException("Contrato sem condição de pagamento para calcular o vencimento")
        return vencimentos(condicao, valor, inicio)
    }

    /** O unico calculo de vencimento por condicao na venda futura: emissao, previa, troca, equalizacao e emissao interrompida. */
    private fun vencimentos(condicao: Int, valor: BigDecimal, inicio: LocalDate): List<PaymentDueDates> =
        HandlePaymentTermsLines(paymentService.getParcelas(condicao)).calculaVencimentos(valor.toString(), inicio, DIA_A_MAIS)

    /** As parcelas que [createAdiantamentoBycontrato] grava; a previa da emissao mostra estas mesmas. */
    fun parcelasEmissao(contrato: Contrato, saldo: BigDecimal, ultimoVencimento: LocalDate?,
                        order: OrderSales? = null): List<PaymentDueDates> =
        if (ultimoVencimento != null)
            listOf(PaymentDueDates(saldo, ultimoVencimento))
        else vencimentos(contrato.U_condicaoPagamento
            ?: (order ?: pedidoDoContrato(contrato)).paymentGroupCode
            ?: throw Exception("Erro ao pegar da condição de pagamento"), saldo, CarimboPortal.hoje())

    /** Retorna avisos de falha no registro do boleto quando a emissão automática está ligada. */
    fun createAdiantamentoBycontrato(contrato: Contrato, saldo: BigDecimal,
                                   ultimoVencimento: LocalDate?,
                                   /** Cada adiantamento ja gravado (e conferido), para o historico do contrato. */
                                   aoCriar: (Document) -> Unit = {},
                                   operacao: String? = null,
                                   verificar: () -> Unit): List<String> {
        val order = pedidoDoContrato(contrato)
        return criarAdiantamentos(contrato, order, parcelasEmissao(contrato, saldo, ultimoVencimento, order), aoCriar,
            verificar, operacao = operacao)
    }

    private fun pedidoDoContrato(contrato: Contrato): OrderSales = try {
        orderService.getById(contrato.U_orderDocEntry).tryGetValue<OrderSales>()
    } catch (e: Exception) {
        throw Exception("O pedido do contrato não foi encontrado")
    }

    /**
     * Parcelas ja calculadas. [aoFalharBoleto]: falha no registro automático após gravar o adiantamento. [operacao]: cada adiantamento
     * leva "<operacao>|<n>" ([primeira] = n da primeira parcela da lista); o que uma tentativa anterior ja gravou nao e
     * gravado de novo nem ganha outro boleto, e volta em [aoEncontrar].
     */
    fun createAdiantamentosParcelas(contrato: Contrato, parcelas: List<PaymentDueDates>, aoCriar: (Document) -> Unit,
                                    verificar: () -> Unit, aoFalharBoleto: (Document) -> Unit = {}, operacao: String? = null,
                                    primeira: Int = 1, aoEncontrar: (Document) -> Unit = {}): List<String> =
        criarAdiantamentos(contrato, pedidoDoContrato(contrato), parcelas, aoCriar, verificar, aoFalharBoleto, operacao, primeira, aoEncontrar)

    private fun daOperacao(contrato: Contrato, marca: String): Document? =
        get(Filter(
            Predicate("U_operacao_portal", marca, Condicao.EQUAL),
            Predicate("U_venda_futura", contrato.DocEntry ?: throw IllegalStateException("Contrato sem DocEntry"), Condicao.EQUAL),
            Predicate("Cancelled", br.andrew.sap.model.enums.Cancelled.tNO, Condicao.EQUAL),
        )).tryGetValues<Document>().firstOrNull()

    private fun salvarParcela(contrato: Contrato, parcela: PaymentDueDates, order: OrderSales, marca: String?): Document {
        if (marca == null) return adiantamentosVendaFuturaSave(contrato, parcela, order)
        val adiantamento = adiantamentosVendaFuturaWithoutSave(contrato, parcela, order) as DownPayment
        adiantamento.journalMemo = textoEmissao(contrato)
        adiantamento.comments = adiantamento.journalMemo
        adiantamento.U_operacao_portal = marca
        return try {
            save(adiantamento).tryGetValue<Document>()
        } catch (e: Exception) {
            // Resposta perdida: o SAP pode ter gravado
            if (!AndamentoOperacao.respostaPerdida(e)) throw e
            // a falha desta busca nao pode esconder que a parcela pode ter sido gravada
            val gravado = try { daOperacao(contrato, marca) } catch (busca: Exception) { e.addSuppressed(busca); null }
            gravado ?: throw e
        }
    }

    private fun criarAdiantamentos(contrato: Contrato, order: OrderSales, parcelas: List<PaymentDueDates>,
                                   aoCriar: (Document) -> Unit, verificar: () -> Unit,
                                   aoFalharBoleto: (Document) -> Unit = {}, operacao: String? = null, primeira: Int = 1,
                                   aoEncontrar: (Document) -> Unit = {}): List<String> {
        val avisos = mutableListOf<String>()
        parcelas.forEachIndexed { indice, it ->
            val marca = operacao?.let { op -> "$op|${primeira + indice}" }
            marca?.let { m -> daOperacao(contrato, m) }?.let { existente -> aoEncontrar(existente); return@forEachIndexed }
            val adiantamento = try {
                verificar()
                val salvo = salvarParcela(contrato, it, order, marca).also(aoCriar)
                if (!boletoAutomatico) return@forEachIndexed
                // Trava perdida depois do POST: nao gera o boleto (outra operacao pode estar no contrato), mas diz
                // qual ODPI ficou gravada sem ele; a proxima emissao tambem avisa (semBoleto).
                try { verificar() } catch (e: Exception) {
                    throw IllegalStateException("O adiantamento Nº ${salvo.docNum} (DocEntry ${salvo.docEntry}) foi gravado, " +
                        "mas a operação perdeu a trava do contrato antes do boleto. Gere o boleto pela cobrança.", e)
                }
                salvo
            } catch (e: Exception) {
                // an earlier installment may already exist without a boleto: do not lose that warning
                if (avisos.isNotEmpty()) {
                    logger.warn("Emissao do contrato {} interrompida; pendencias ja geradas: {}", contrato.DocEntry, avisos)
                    e.addSuppressed(IllegalStateException("Pendências já geradas: " + avisos.joinToString(" | ")))
                }
                throw e
            }
            try{
                bankplus.geraBoletos(
                    adiantamento.getBPL_IDAssignedToInvoice().toInt(),
                    adiantamento.docEntry ?: throw Exception("Falha ao obter docentry do adiantamento"),
                    0,
                    OrigemBoletoEnum.adiantamento)
            }catch (e : Exception){
                logger.error("Erro ao gerar boleto",e)
                aoFalharBoleto(adiantamento)
                avisos += "Adiantamento Nº ${adiantamento.docNum} (DocEntry ${adiantamento.docEntry}) gerado, mas o boleto " +
                    "não foi registrado no BankPlus (${e.message ?: e.javaClass.simpleName}). Gere o boleto pela cobrança."
            }
        }
        return avisos
    }

    private companion object {
        /** A parcela da venda futura vence um dia depois do prazo da condicao: a vista vence no dia seguinte, 30 dias vencem em 31. */
        const val DIA_A_MAIS = 1
    }
}

/** Texto que toda emissao do portal grava no adiantamento. A primeira emissao do contrato e achada por ele: nao mudar. */
internal fun textoEmissao(contrato: Contrato) = "Fatura de adiantamento venda futura. Contrato ${contrato.DocEntry}"
