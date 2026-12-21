package br.andrew.sap.services.documents

import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.bank.Payment
import br.andrew.sap.model.bank.PaymentInvoice
import br.andrew.sap.model.dto.InstallmentPixConsulta
import br.andrew.sap.model.payment.HandlePaymentTermsLines
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.model.uzzipay.Transaction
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
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.bank.PaymentTermsTypesService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.RestTemplate
import br.andrew.sap.model.exceptions.SapGenericException
import java.math.BigDecimal
import java.time.LocalDate

@Service
class DownPaymentService(env: SapEnvrioment,
                         val sqlQueriesService: SqlQueriesService,
                         private val orderService: OrdersService,
                         private val paymentService : PaymentTermsTypesService,
                         private val bankplus : BankPlusService,
                         private val accountsReceivableService: AccountsReceivableService,
                         private val incomingPaymentService: IncomingPaymentService,
                         private val creditNotesService: CreditNotesService,
                         private val batchService: BatchService,
                         private val journalEntriesService: JournalEntriesService,
                         private val pixService: DynamicPixQrCodeService,
                         private val businessPartnersService: BusinessPartnersService,
                         @Value("\${venda-futura.adiantamento-item:none}") val vfItemAdiantamento : String,
                         @Value("\${venda-futura.adiantamento-utilizacao:66}") val vfUtilizacao : Int,
                         @Value("\${adiantamento-vf.formaPagamento:none}") vfFormaPagamento : String,
                         restTemplate: RestTemplate,
                         authService: AuthService,
) : EntitiesService<Document>(env, restTemplate, authService) {

    val vfFormaPagamento: String? = if(vfFormaPagamento == "none")  null else vfFormaPagamento

    val logger: Logger = LoggerFactory.getLogger(DownPaymentService::class.java)

    override val carimbo = TipoCarimbo.DOCUMENTO

    override fun path(): String {
        return "/b1s/v1/DownPayments"
    }

    fun adiantamentosVendaFuturaSave(contrato: Contrato, paymentInfo: PaymentDueDates, pedido: Document? = null): Document {
        val adiantamento = adiantamentosVendaFuturaWithoutSave(contrato,paymentInfo,pedido)
        adiantamento.journalMemo = "Fatura de adiantamento venda futura. Contrato ${contrato.DocEntry}"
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
            throw Exception("O parametro [venda-futura.adiantamento-item] nao pode ser $vfItemAdiantamento")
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
     * So a falha da consulta ao SAP cai no fallback (nulo): SapGenericException (4xx convertido por
     * getById), RestClientResponseException (status HTTP de erro, ex. 5xx) e
     * ResourceAccessException (I/O, timeout). Nao captura RestClientException generica: o RestTemplate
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
            logFallbackPedido(contrato, e)
            null
        } catch (e: ResourceAccessException) {
            logFallbackPedido(contrato, e)
            null
        }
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

    fun getOurNumbersByContratoVendaFutura(id: Int): List<String> {
        return getByContratoVendaFutura(id)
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
        getByContratoVendaFutura(id)
            .filter {
                it.DocumentStatus == DocumentStatus.bost_Open &&
                    it.Cancelled != br.andrew.sap.model.enums.Cancelled.tYES
            }
            .forEach { document ->
                val docEntry = document.docEntry
                    ?: throw Exception("Adiantamento do contrato $id sem DocEntry")
                val downPayment = getById(docEntry).tryGetValue<DownPayment>()
                createPix(downPayment, listOf(), jurosMoraPercent)
            }
        return getByContratoVendaFuturaStatus(id, jurosMoraPercent)
    }

    fun createPix(
        downPayment: DownPayment,
        parcelas: List<Int> = listOf(),
        jurosMoraPercent: Double = 0.0
    ): List<Installment> {
        if(downPayment.documentInstallments.isNullOrEmpty()) {
            throw Exception(
                "O adiantamento ${downPayment.docEntry} do contrato ${downPayment.U_venda_futura} " +
                    "nao possui parcelas no SAP"
            )
        }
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
        val installmentsAtualizadas = requests.mapNotNull {
            downPayment.setPix(it, pixService.genereateFor(it))
        }
        updatePixInstallments(
            downPayment.docEntry ?: throw Exception("DocEntry do adiantamento nao pode ser nulo"),
            installmentsAtualizadas
        )
        return parcelasSolicitadas
    }

    fun updatePixInstallments(docEntry: Int, installments: List<Installment>) {
        PixInstallmentUpdater.atualizar(
            this, sqlQueriesService, "down-payment-installment-pix-persistido.sql",
            docEntry, installments, "do adiantamento"
        )
    }

    fun getPixsGeradosParaConsulta(dataReferencia: String): List<InstallmentPixConsulta> {
        return sqlQueriesService.getAll(
            "down-payment-installment-pix-consulta.sql",
            listOf(Parameter("now", dataReferencia))
        )
    }

    fun getPixsVencidos(dataReferencia: String): List<InstallmentPixConsulta> {
        return sqlQueriesService.getAll(
            "down-payment-installment-pix-expirado.sql",
            listOf(Parameter("now", dataReferencia))
        )
    }

    fun getDownPaymentByIdPix(reference: String): DownPayment {
        val list = sqlQueriesService.execute(
            "down-payment-by-pix-reference.sql",
            listOf(Parameter("reference", reference))
        )?.tryGetValues<DocEntry>()
            ?.mapNotNull { getBy(it).tryGetValue<DownPayment>() } ?: listOf()
        if(list.size > 1) throw Exception("Mais de um adiantamento encontrado para o pix ${reference}")
        return list.firstOrNull() ?: throw Exception("Nenhum adiantamento encontrado para o pix ${reference}")
    }

    fun baixaPixBy(downPayment: DownPayment, installment: Installment, transaction: Transaction, conta: ContaUzziPayPix): Transaction {
        return accountsReceivableService.baixaPixBy(downPayment, installment, transaction, conta)
    }

    fun estornarPorDevolucao(
        downPayment: DownPayment,
        motivo: String = "Estorno automatico de adiantamento PIX expirado."
    ): CreditNotes {
        val docEntry = downPayment.docEntry ?: throw Exception("DocEntry do adiantamento nao pode ser nulo")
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
        val exp = Exception("Nao foi possivel buscar o adianemtno, entrega de venda sem id contrato")
        return adiantamentosAbertos(invoice.CardCode,invoice.U_venda_futura?: throw exp)
    }

    fun adiantamentosAbertos(cardCode : String, vendaFutura : Int): List<DownPayment> {
        val adiantamentoFilter = Filter(
            Predicate("U_venda_futura",vendaFutura,Condicao.EQUAL),
            Predicate("CardCode",cardCode,Condicao.EQUAL),
            Predicate("DocumentStatus", DocumentStatus.bost_Close,Condicao.EQUAL),
            //Talvez DownPaymentStatus indique se tem saldo a apropriar ou nao
        )
        return get(adiantamentoFilter).tryGetValues<DownPayment>()
            .filter { !foiDevolvido(it.docEntry!!) }
            .map{
                val apropriacoes : List<Soma> = sqlQueriesService
                    .execute("adiantamento-apropriado.sql", Parameter("docEntry",it.docEntry!!))
                    ?.tryGetValues<Soma>() ?: listOf(Soma(BigDecimal.ZERO))
                if(apropriacoes.size > 1)
                    throw Exception("Nao pode ter mais de uma apropriacao para um adiantamento")
                it.apropriado = apropriacoes.firstOrNull()?.soma ?: BigDecimal.ZERO
                it
        }
    }

    /**
     * Total ja sacado (apropriado) desse adiantamento - soma de INV9.DrawnSum das notas
     * nao canceladas. Mesma consulta usada dentro de adiantamentosAbertos, exposta aqui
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
     * [inicio] - a mesma regra de "Gerar adiantamentos" quando o contrato nao tem adiantamento valido.
     * Usada pela troca quando o contrato nao tem adiantamento em aberto para servir de referencia.
     */
    fun vencimentosPelaCondicao(contrato: Contrato, valor: BigDecimal, inicio: LocalDate): List<PaymentDueDates> {
        val condicao = contrato.U_condicaoPagamento
            ?: buscaPedidoOrigem(contrato)?.tryGetValue<OrderSales>()?.paymentGroupCode
            ?: throw IllegalStateException("Contrato sem condicao de pagamento para calcular o vencimento")
        return HandlePaymentTermsLines(paymentService.getParcelas(condicao)).calculaVencimentos(valor.toString(), inicio, 0)
    }

    fun parcelasEmissao(contrato: Contrato, order: OrderSales, saldo: BigDecimal, ultimoVencimento: LocalDate?,
                        carenciaDias: Int): List<PaymentDueDates> =
        if (ultimoVencimento != null)
            listOf(PaymentDueDates(saldo, ultimoVencimento))
        else {
            val termos = HandlePaymentTermsLines(
                paymentService.getParcelas(contrato.U_condicaoPagamento ?: order.paymentGroupCode
                    ?: throw Exception("Erro ao pegar da condição de pagamento")))
            termos.calculaVencimentos(saldo.toString(), LocalDate.now(), carenciaDias)
        }

    /** Returns warnings for the user: an ODPI created whose boleto BankPlus did not register. */
    fun createAdiantamentoBycontrato(contrato: Contrato, carenciaDias: Int, saldo: BigDecimal,
                                   ultimoVencimento: LocalDate?,
                                   /** Cada adiantamento ja gravado (e conferido), para o historico do contrato. */
                                   aoCriar: (Document) -> Unit = {},
                                   verificar: () -> Unit): List<String> {
        val order = pedidoDoContrato(contrato)
        return criarAdiantamentos(contrato, order, parcelasEmissao(contrato, order, saldo, ultimoVencimento, carenciaDias), aoCriar, verificar)
    }

    private fun pedidoDoContrato(contrato: Contrato): OrderSales = try {
        orderService.getById(contrato.U_orderDocEntry).tryGetValue<OrderSales>()
    } catch (e: Exception) {
        throw Exception("O pedido do contrato nao foi encontrado")
    }

    /** Parcelas ja calculadas (equalizacao dos titulos). [aoFalharBoleto]: adiantamento gravado sem boleto no BankPlus. */
    fun createAdiantamentosParcelas(contrato: Contrato, parcelas: List<PaymentDueDates>, aoCriar: (Document) -> Unit,
                                    verificar: () -> Unit, aoFalharBoleto: (Document) -> Unit): List<String> =
        criarAdiantamentos(contrato, pedidoDoContrato(contrato), parcelas, aoCriar, verificar, aoFalharBoleto)

    private fun criarAdiantamentos(contrato: Contrato, order: OrderSales, parcelas: List<PaymentDueDates>,
                                   aoCriar: (Document) -> Unit, verificar: () -> Unit,
                                   aoFalharBoleto: (Document) -> Unit = {}): List<String> {
        val avisos = mutableListOf<String>()
        parcelas.forEach {
            val adiantamento = try {
                verificar()
                this.adiantamentosVendaFuturaSave(contrato,it,order).also { verificar() }.also(aoCriar)
            } catch (e: Exception) {
                // an earlier installment may already exist without a boleto: do not lose that warning
                if (avisos.isNotEmpty()) {
                    logger.warn("Emissao do contrato {} interrompida; pendencias ja geradas: {}", contrato.DocEntry, avisos)
                    e.addSuppressed(IllegalStateException("Pendencias ja geradas: " + avisos.joinToString(" | ")))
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
                    "nao foi registrado no BankPlus (${e.message ?: e.javaClass.simpleName}). Gere o boleto pela cobranca."
            }
        }
        return avisos
    }
}
