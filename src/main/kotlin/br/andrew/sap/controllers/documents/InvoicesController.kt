package br.andrew.sap.controllers.documents

import br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda
import br.andrew.sap.controllers.comercial.AcessoContratoNegadoException
import br.andrew.sap.infrastructure.BoletoIdsConfig
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.bankplus.Boleto
import br.andrew.sap.model.dto.InstallmentPixResumo
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.forca.PedidoVenda
import br.andrew.sap.model.producao.BatchStock
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.Fatura
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.documents.DocumentForAngular
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.fiscal.lendoBoletoNoBanco
import br.andrew.sap.services.cadastro.SalesPersonsService
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.beans.factory.annotation.Value
import org.springframework.web.bind.annotation.*


@RestController
@RequestMapping("invoice")
class InvoicesController(
    val invoice: InvoiceService,
    val bankPlusService : BankPlusService,
    val pedidoVenda: OrdersService,
    val salesPersonsService: SalesPersonsService,
    @Value("\${pix.juros.mora.percent:0}") val jurosMoraPercent: Double
) {

    val logger = LoggerFactory.getLogger(InvoicesController::class.java)

    @GetMapping("")
    fun get(pages : Pageable): Any {
        return invoice.get(Filter(),OrderBy(mapOf("DocEntry" to Order.DESC)),pages).tryGetPageValues<Invoice>(pages)
    }

    @GetMapping("raw")
    fun rw(pages : Pageable): Any {
        return invoice.get(Filter(),OrderBy(mapOf("DocEntry" to Order.DESC)),pages)
    }

    @GetMapping("{id}")
    fun getById(@PathVariable id : String) : Any{
        return invoice.getById("$id")
    }

    //TODO adicionar validacao de cardcode, ao fazer login adicionar o id do parceiro no token
    @GetMapping("/cardcode/{cardcode}/payment")
    fun getByCardCode(@PathVariable cardcode : String,
                      @RequestParam(required = false) numeroNf : Int? = null,
                      @RequestParam(required = false) dataInicial : String? = null,
                      @RequestParam(required = false) dataFinal : String? = null,
                      @RequestParam(required = false) status : DocumentStatus? = null,
                      @RequestParam(required = false) salesPersonCode : Int? = null,
                      page : Pageable) : Page<Fatura> {
        val filter = Filter(
            Predicate("CardCode","$cardcode",Condicao.EQUAL),
            Predicate("SequenceModel","39",Condicao.IN),
            Predicate(Cancelled.tNO,Condicao.EQUAL),
        ).also {
            if(numeroNf !=null )
                it.add(Predicate("SequenceSerial",numeroNf,Condicao.EQUAL))
            if(dataInicial !=null )
                it.add(Predicate("DocDate",dataInicial,Condicao.GREAT_EQUAL))
            if(dataFinal !=null )
                it.add(Predicate("DocDate",dataFinal,Condicao.LESS_EQUAL))
            if(status != null)
                it.add(Predicate("DocumentStatus",status.typeName,Condicao.EQUAL))
            if(salesPersonCode != null)
                it.add(Predicate("SalesPersonCode",salesPersonCode,Condicao.EQUAL))
        }
        return enriqueceVendedores(invoice.get(filter, OrderBy("DocDate",Order.DESC),page)
            .tryGetPageValues<Document>(page)).map { Fatura(it,BoletoIdsConfig.ids) }
    }

    private fun <T : Document> enriqueceVendedores(page: Page<T>): Page<T> {
        val vendedores = page.content
            .map { it.salesPersonCode }
            .filter { it != -1 }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.let {
                salesPersonsService.get(Filter(Predicate("SalesEmployeeCode", it, Condicao.IN)))
                    .tryGetValues<br.andrew.sap.model.sap.cadastro.SalePerson>()
                    .associateBy { vendedor -> vendedor.SalesEmployeeCode }
            } ?: emptyMap()
        page.content.forEach { documento ->
            documento.salesEmployeeName = vendedores[documento.salesPersonCode]?.SalesEmployeeName
        }
        return page
    }

    @GetMapping("{id}/create-pix")
    fun createPix(@PathVariable id : Int) : List<Installment>{
        return invoice.createPix(id, listOf(), jurosMoraPercent)
    }

    @GetMapping("{id}/baixa-pix")
    fun baixaPix(@PathVariable id : Int) : Any{
        return invoice.baixaPixBy(DocEntry(id))
    }

    @GetMapping("{id}/boletos")
    fun getBoleto(@PathVariable id : String, auth: Authentication) : List<Boleto>{
        val invoice = invoice.getById("$id").tryGetValue<Invoice>()
        exigirLeitura(invoice, auth)
        return lendoBoletoNoBanco { bankPlusService.getBoletosBy(
            invoice.getBPL_IDAssignedToInvoice(),
            invoice.docEntry.toString()) }
    }

    @GetMapping("/{id}/parcela/{idParcela}", produces = ["application/pdf"])
    fun getPdf(@PathVariable id : String, @PathVariable idParcela : String, auth: Authentication) : ByteArray? {
        val boletos = getBoleto(id, auth)
        val boleto = boletos.firstOrNull{ it.numeroDaParcela.toString() == idParcela } ?: throw Exception("Boleto nao encontrado")
        return lendoBoletoNoBanco { bankPlusService.getPdf(boleto.id.toString()) }
    }

    /** O vendedor_viewer e os papeis da venda futura so imprimem o que veem. Os outros papeis destas rotas seguem como estavam. */
    private fun exigirLeitura(nota: Invoice, auth: Authentication) {
        val usuario = auth as? User ?: return
        if (usuario.roles.none { it in IMPRIMEM_O_QUE_VEEM } || usuario.roles.any { it in IMPRIMEM_QUALQUER_NOTA }) return
        if (!AcessoLeituraDocumentoVenda.pode(usuario, nota.salesPersonCode, nota.getBPL_IDAssignedToInvoice().toIntOrNull()))
            throw AcessoContratoNegadoException("Você não tem permissão para ver este documento.")
    }

    private companion object {
        val IMPRIMEM_O_QUE_VEEM = setOf(User.VIEWER, "vf_adiantamento", "vf_devolucao_entrega")
        val IMPRIMEM_QUALQUER_NOTA = setOf("vendedor", "vendedor_admin", "cobranca", "business_partner", "controladoria")
    }

    @GetMapping("pix")
    fun teste() : List<InstallmentPixResumo> {
        return invoice.getAllPixs()
    }
}
