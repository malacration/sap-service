package br.andrew.sap.controllers.financeiro
import br.andrew.sap.controllers.comercial.AcessoContratoNegadoException
import br.andrew.sap.controllers.comercial.LeituraContratoVendaFutura
import br.andrew.sap.model.sap.documents.base.PixControleData
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.comercial.PixRequestAdiantamento
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.dto.PixGeradoResponse
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.PixDocType
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.matches
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.TransactionsPixService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController


@RestController
@RequestMapping("pix")
class PixController(
    val transactionsPixService: TransactionsPixService,
    val invoiceService: InvoiceService,
    val pixPaymentVerificationService: PixPaymentVerificationService,
    val pixDynamicService : DynamicPixQrCodeService,
    val adiantamentoService : DownPaymentService,
    @Value("\${pix.adiantamento-item:none}") val pixItemAdiantamento : String,
    @Value("\${pix.utilizacao:-1}") val utilizacao : Int,
    @Value("\${pix.juros.mora.percent:0}") val jurosMoraPercent: Double){

    private val logger = LoggerFactory.getLogger(PixController::class.java)

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var leituraContrato: LeituraContratoVendaFutura

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var travaPix: TravaContratoVendaFutura

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var camposPix: br.andrew.sap.services.uzzipay.PixCamposSap

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var saldoPixPedido: br.andrew.sap.services.uzzipay.SaldoPixPedidoService

    @GetMapping("pedido/{docEntry}/saldo")
    fun saldoPedido(@PathVariable docEntry: Int): br.andrew.sap.services.uzzipay.SaldoPixPedido =
        saldoPixPedido.consultar(docEntry)

    @GetMapping()
    fun test() : Any?{
        return "ok"
    }

    @PostMapping("gerar-chave")
    fun gerarChavePixByValor(
        @RequestBody pixRequest : PixRequestAdiantamento,
        auth : Authentication
    ): PixGeradoResponse {
        if(auth !is User)
            throw Exception("Não foi possivel fazer a conversão de auth para User")
        // as telas mandam o pedido de venda ou nenhum documento (PIX avulso); outro tipo passaria sem conferir saldo nem trava
        if (pixRequest.docEntry != null && pixRequest.documentTypes != DocumentTypes.oOrders)
            throw br.andrew.sap.services.comercial.PedidoRecusadoException("O PIX por documento só pode ser gerado para pedido de venda.")
        val pedido = pixRequest.docEntry
        return if (pedido == null) gerarPixAdiantamento(pixRequest, auth) { }
        else travaPix.executarPixPedido(pedido) { verificar -> gerarPixAdiantamento(pixRequest, auth, verificar) }
    }

    private fun gerarPixAdiantamento(
        pixRequest: PixRequestAdiantamento,
        auth: User,
        verificar: () -> Unit
    ): PixGeradoResponse {
        val adiantamentoOld = if(pixRequest.docEntry != null && pixRequest.documentTypes == DocumentTypes.oOrders){
            val filterAdiantamentoOld = Filter(
                Predicate("U_TX_DocEntryRef",pixRequest.docEntry, Condicao.EQUAL),
                Predicate("U_TX_DocTypeRef", DocumentTypes.oOrders.value, Condicao.EQUAL),
                Predicate("DocumentStatus",DocumentStatus.bost_Open, Condicao.EQUAL),
            )
            adiantamentoService.get(filterAdiantamentoOld)
                .tryGetValues<DownPayment>()
                .firstOrNull()
        }else null
        if (adiantamentoOld != null) {
            val numero = adiantamentoOld.docNum?.takeIf { it.isNotBlank() }?.let { "Nº $it" }
                ?: "(DocEntry ${requireNotNull(adiantamentoOld.docEntry)})"
            throw IllegalStateException("Já existe o adiantamento $numero para este pedido. " +
                "Solicite ao financeiro o cancelamento desse adiantamento antes de gerar outro PIX.")
        }
        if (pixRequest.docEntry != null && pixRequest.documentTypes == DocumentTypes.oOrders)
            saldoPixPedido.exigirDisponivel(pixRequest.docEntry, pixRequest)
        if(pixItemAdiantamento == "none")
            throw Exception("Não foi configurado um item de pix para o adiantamento")
        val linhas = listOf(Product(pixItemAdiantamento,"1",pixRequest.valor.toString(),utilizacao))
        val adiantamento = DownPayment(
            pixRequest.cardCode,
            PixControleData.hoje().toString(),
            linhas,
            pixRequest.idFilial.toString())
        adiantamento.comments = (
                "Origem: ${pixRequest.origem()}. Gerado pelo usuario " +
                        auth._name
                ).take(254)
        adiantamento.U_TX_DocEntryRef = pixRequest.docEntry
        adiantamento.U_TX_DocTypeRef = pixRequest.documentTypes?.value
        camposPix.exigir()
        val immediate = pixRequest.getImmediateRequest()
        verificar()
        val dadosPix = pixDynamicService.genereateFor(immediate)
        if (pixRequest.documentTypes == DocumentTypes.oOrders) {
            // O cabeçalho guarda a referência mesmo quando o PATCH da parcela não é confirmado.
            adiantamento.comments = ("[PIX-REF:${dadosPix.data.reference}] " + adiantamento.comments.orEmpty()).take(254)
            adiantamento.U_pix_expira_em = PixControleData.formatar(PixControleData.agora().plusSeconds(immediate.expiration.toLong()))
        }
        val docEntry = try {
            verificar()
            adiantamentoService.save(adiantamento).tryGetValue<DownPayment>().docEntry
                ?: throw Exception("Falha ao obter docEntry do adiantamento gerado")
        } catch (e: Exception) {
            logger.error("Gravação de adiantamento não confirmada. Referência {}, documento base {} {}, parcela {}",
                dadosPix.data.reference, pixRequest.documentTypes, pixRequest.docEntry, immediate.getInstallmentId())
            throw e
        }
        var parcelaId: Int? = null
        return try {
            val adiantamentoComParcelas = adiantamentoService.getById(docEntry).tryGetValue<DownPayment>()
            val installmentAtualizado = adiantamentoComParcelas.documentInstallments?.firstOrNull()
                ?.setPix(immediate, dadosPix)
                ?: throw Exception("Parcela do adiantamento não encontrada para associar o pix")
            parcelaId = installmentAtualizado.InstallmentId
            verificar()
            adiantamentoService.updatePixInstallments(docEntry, listOf(installmentAtualizado))
            installmentAtualizado.DocEntry = docEntry
            PixGeradoResponse(installmentAtualizado, 0.0)
        } catch (e: Exception) {
            logger.error("Gravação de PIX não confirmada. Referência {}, documento ODPI {}, parcela {}",
                dadosPix.data.reference, docEntry, parcelaId)
            if (pixRequest.documentTypes == DocumentTypes.oOrders) {
                throw IllegalStateException("Não foi possível confirmar o PIX do adiantamento $docEntry. Solicite a conciliação manual antes de gerar outro PIX.")
            }
            if (e !is br.andrew.sap.services.comercial.ContratoOcupadoException) {
                estornarAdiantamentoGerado(docEntry, e)
            }
            throw e
        }
    }

    private fun estornarAdiantamentoGerado(docEntry: Int, erroOriginal: Exception) {
        var referencia = docEntry.toString()
        try {
            val adiantamento = adiantamentoService.getById(docEntry).tryGetValue<DownPayment>()
            referencia = adiantamento.docNum ?: referencia
            adiantamentoService.estornarPorDevolucao(
                adiantamento,
                "Estorno automatico por falha ao gravar dados do PIX."
            )
        } catch (estornoError: Exception) {
            erroOriginal.addSuppressed(estornoError)
            logger.error("Falha ao estornar adiantamento {} apos erro na geracao do pix", docEntry)
            throw Exception(
                "${erroOriginal.message}. Nao foi possivel estornar o adiantamento $referencia automaticamente," +
                        " faca a devolucao manual antes de gerar um novo PIX.",
                erroOriginal
            )
        }
    }

    @GetMapping("gerar-chave/docType/{pixDocType}/docEntry/{docEntry}/parcela/{parcela}")
    fun gerarChave(
        @PathVariable pixDocType : PixDocType,
        @PathVariable docEntry : Int,
        @PathVariable parcela : Int,
        @RequestParam("juros", defaultValue = "true") juros: Boolean = true,
        auth : Authentication
    ): List<PixGeradoResponse> {
        if(auth !is User)
            throw Exception("Não foi possivel fazer a conversão de auth para User")
        if(!auth.isAllCreatePix(juros))
            throw Exception("Não é permitido criar pix!")
        val jurosPercent = if(juros) jurosMoraPercent else 0.0
        if (pixDocType.matches(DocumentTypes.oInvoices)) {
            return invoiceService.createPix(docEntry, parcela, jurosPercent).map { installment ->
                PixGeradoResponse(installment, jurosPercent)
            }
        } else {
            throw Exception("Tipo de documento não permitido para gerar chave pix")
        }
    }

    @GetMapping("checar-chave/docType/{pixDocType}/docEntry/{docEntry}/parcela/{parcela}")
    fun checkChave(
        @PathVariable pixDocType : PixDocType,
        @PathVariable docEntry : Int,
        @PathVariable parcela : Int,
        auth: Authentication,
    ): Transaction {
       return if (pixDocType.matches(DocumentTypes.oInvoices)) travaPix.executarPixNota(docEntry) { verificar ->
            val invoice = invoiceService.getById(docEntry)
                .tryGetValue<Invoice>()
            val parcelaPix = invoice.documentInstallments?.firstOrNull { it.InstallmentId == parcela }
            verificar()
            pixPaymentVerificationService.conferirManualmente(
                invoice,
                parcelaPix ?: throw Exception("Referencia a Parcela não encontrada")
            )
        }else if(pixDocType.matches(DocumentTypes.oDownPayments)) {
           val document = adiantamentoService.getById(docEntry)
               .tryGetValue<DownPayment>()
           exigirLeituraDoContrato(document, auth)
           val contrato = document.U_venda_futura?.takeIf { it > 0 }
           val pedido = document.U_TX_DocEntryRef?.takeIf { document.U_TX_DocTypeRef == DocumentTypes.oOrders.value }
           travaPix.executarPixAdiantamento(docEntry, pedido, contrato) { verificar ->
               val atual = adiantamentoService.getById(docEntry).tryGetValue<DownPayment>()
               check(atual.U_venda_futura == document.U_venda_futura &&
                   atual.U_TX_DocEntryRef == document.U_TX_DocEntryRef && atual.U_TX_DocTypeRef == document.U_TX_DocTypeRef) {
                   "O vínculo do adiantamento mudou. Atualize o documento."
               }
               val parcelaPix = atual.documentInstallments?.firstOrNull { it.InstallmentId == parcela }
               verificar()
               pixPaymentVerificationService.conferirManualmente(
                   atual, parcelaPix ?: throw IllegalStateException("Referência da parcela não encontrada")
               )
           }
       }
       else {
            throw Exception("Tipo de documento não permitido para consultar chave pix")
        }
    }

    private fun exigirLeituraDoContrato(adiantamento: DownPayment, auth: Authentication) {
        val contrato = adiantamento.U_venda_futura?.takeIf { it > 0 } ?: return
        if (auth !is User || !(auth.isAdmin() || auth.isAllCreatePix(juros = true)))
            throw AcessoContratoNegadoException("Você não tem permissão para consultar o PIX deste contrato.")
        leituraContrato.exigir(contrato, auth)
    }

    /** So consulta, nunca baixa. Referencia de nota, de adiantamento de pedido ou que nao esta no SAP nao tem contrato para conferir. */
    @GetMapping("transaction/{id}")
    fun consultaTransactionQrCode(@PathVariable id : String, auth: Authentication): Transaction {
        adiantamentoService.adiantamentosDoPix(id).forEach { exigirLeituraDoContrato(it, auth) }
        val transaction = transactionsPixService.getBy(id)
        // o banco pode entender o texto de outro jeito (espaco, parametro a mais): vale a referencia que ele respondeu
        if (transaction.txId != id)
            adiantamentoService.adiantamentosDoPix(transaction.txId).forEach { exigirLeituraDoContrato(it, auth) }
        return transaction
    }
}
