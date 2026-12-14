package br.andrew.sap.controllers.documents

import br.andrew.sap.events.OrderSalesSaveEvent
import br.andrew.sap.infrastructure.WarehouseDefaultConfig
import br.andrew.sap.infrastructure.configurations.DistribuicaoCustoByBranchConfig
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.dto.AutorizacaoPendenteDto
import br.andrew.sap.model.dto.PedidoTesteRequest
import br.andrew.sap.model.dto.PixGeradoResponse
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.exceptions.CreditException
import br.andrew.sap.model.forca.PedidoVenda
import br.andrew.sap.model.dto.OrderSalesLineItem
import br.andrew.sap.model.dto.OrderSalesListItem
import br.andrew.sap.model.sap.cadastro.Localidade
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sistema.TipoDocumentoAutorizacao
import br.andrew.sap.services.*
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.autorizacao.AutorizacaoService
import br.andrew.sap.services.autorizacao.RegraAutorizacaoService
import br.andrew.sap.services.documents.DocumentForAngular
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.documents.PedidoTesteService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.LocalidadeService
import br.andrew.sap.services.logistica.RegiaoService
import br.andrew.sap.services.pricing.ComissaoService
import br.andrew.sap.services.stock.ItemsService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import br.andrew.sap.services.integracao.TelegramRequestService

@RestController
@RequestMapping("pedido-venda")
class OrderSalesController(val ordersService: OrdersService,
                           val itemService : ItemsService,
                           private val downPaymentService: DownPaymentService,
                           private val pedidoTesteService: PedidoTesteService,
                           val comissaoService: ComissaoService,
                           val telegramService : TelegramRequestService,
                           val applicationEventPublisher: ApplicationEventPublisher,
                           val sqlQueriesService : SqlQueriesService,
                           val businessPartnersService : BusinessPartnersService,
                           val regiaoService : RegiaoService,
    val localidadeService: LocalidadeService,
                           val regraAutorizacaoService: RegraAutorizacaoService,
                           val autorizacaoService: AutorizacaoService,
                           val carregamentoService: br.andrew.sap.services.logistica.CarregamentoService,
                           @Value("\${pedido-venda.teste.enable:false}") private val pedidoVendaTesteHabilitado: Boolean,
                           @Value("\${frete.manual:false}") private val freteManual: Boolean
) {

    val logger = LoggerFactory.getLogger(OrderSalesController::class.java)

    @PostMapping("")
    fun saveForSovis(@RequestBody pedido : PedidoVenda): Any {
        val order = pedido.getOrder(itemService,comissaoService).also {
            it.usaBrenchDefaultWarehouse(WarehouseDefaultConfig.warehouses)
            it.setDistribuicaoCusto(DistribuicaoCustoByBranchConfig.distibucoesCustos)
        }
        try {
            val retorno = ordersService.save(order).tryGetValue<OrderSales>()
            applicationEventPublisher.publishEvent(OrderSalesSaveEvent(retorno))
            return retorno;
        }catch (t : CreditException){
            logger.warn(t.message,t)
            return t.getDocumentFake(order).also { applicationEventPublisher.publishEvent(t) }
        }
    }

    @GetMapping("")
    fun get(): List<OrderSales> {
        return ordersService.get(OrderBy(mapOf("DocEntry" to Order.DESC))).tryGetValues<OrderSales>()
    }


    @GetMapping("raw")
    fun raw(): OData {
        return ordersService.get(OrderBy(mapOf("DocEntry" to Order.DESC)))
    }

    @GetMapping("raw/{id}")
    fun rawById(@PathVariable id : String): OData {
        return ordersService.getById(id)
    }

    @GetMapping("listar")
    fun listar(auth: Authentication,
               @RequestParam status: DocumentStatus?,
               @RequestParam filial: Int?,
               @RequestParam cliente: String?,
               @RequestParam data: String?,
               @RequestParam docNum: Int?
    ): ResponseEntity<NextLink<OrderSalesListItem>> {
        if (auth !is User)
            return ResponseEntity.noContent().build()
        return ResponseEntity.ok(ordersService.listar(auth, status, filial, cliente, data, docNum))
    }

    @GetMapping("{docEntry}/linhas")
    fun listarLinhas(@PathVariable docEntry: Int): List<OrderSalesLineItem> {
        return ordersService.listarLinhas(docEntry)
    }

    @PostMapping("listar/nextlink")
    fun listarNextLink(@RequestBody nextLink: String): NextLink<OrderSalesListItem> {
        return ordersService.listarNextLink(nextLink)
    }

    @GetMapping("pix/{docEntry}")
    fun getAdiantamentoPixByOrder(@PathVariable docEntry : Int, page : Pageable) : Page<PixGeradoResponse> {
        val filterPixPedido = Filter(
            Predicate("U_TX_DocEntryRef",docEntry, Condicao.EQUAL),
        )
        val pageResult = downPaymentService.get(filterPixPedido, OrderBy("DocEntry",Order.DESC))
            .tryGetPageValues<Document>(page)
        val conteudo = pageResult.content
            .flatMap{ document -> (document.documentInstallments ?: emptyList()).map { Pair(document, it) }   }
            .mapNotNull { par ->  PixGeradoResponse(par.second,0.0).also {
                it.docEntry = par.first.docEntry
                it.docNum = par.first.docNum
                it.status = par.first.DocumentStatus
            } }

        return PageImpl(
            conteudo,
            pageResult.pageable,
            conteudo.size.toLong()
        )
    }

    @PostMapping("angular")
    fun saveForAngular(@RequestBody pedido : OrderSales, auth : Authentication): ResponseEntity<Any> {
        val document = DocumentForAngular(freteManual).prepareToSave(pedido,itemService,businessPartnersService,regiaoService,localidadeService,auth)
        val motivo = regraAutorizacaoService.avaliar(document)
        if(motivo != null){
            val autorizacao = autorizacaoService.criar(
                TipoDocumentoAutorizacao.PEDIDO_VENDA, motivo, document, (auth as User).userName)
            return ResponseEntity.accepted().body(AutorizacaoPendenteDto(autorizacao.Code, motivo))
        }
        telegramService.send("Criando pedido pelo portal cliente")
        return ResponseEntity.ok(ordersService.save(document).tryGetValue<Document>().also {
            try{
                applicationEventPublisher.publishEvent(it)
            }catch (e : Exception){
                logger.error(e.message,e)
            }
        })
    }

    @PostMapping("gerar-pedidos-teste")
    fun criarPedidosTeste(@RequestBody request: PedidoTesteRequest): ResponseEntity<List<Document>> {
        if (!pedidoVendaTesteHabilitado) {
            return ResponseEntity.notFound().build()
        }
        return ResponseEntity.ok(pedidoTesteService.criarPedidosTeste(request))
    }

    @GetMapping("gerar-pedidos-teste")
    fun criarPedidosTestePorUrl(@RequestParam quantidade: Int,
                                @RequestParam localidade: String,
                                @RequestParam(required = false) filial: Int?,
                                @RequestParam(required = false) dataInicial: String?,
                                @RequestParam(required = false) dataFinal: String?): ResponseEntity<List<Document>> {
        if (!pedidoVendaTesteHabilitado) {
            return ResponseEntity.notFound().build()
        }
        return ResponseEntity.ok(pedidoTesteService.criarPedidosTeste(
            PedidoTesteRequest(
                quantidade = quantidade,
                localidade = localidade,
                filial = filial,
                dataInicial = dataInicial,
                dataFinal = dataFinal
            )
        ))
    }

    @PostMapping("/searchAll")
    fun search(@RequestBody nextLink : String): NextLink<OrderSales> {
        val result = ordersService.fullSearchTextFallBack2(nextLink)
        return result ?: NextLink(emptyList(), "")
    }

    @GetMapping("/pedido/all/{docEntry}/{order2}/order-id")
    fun devolver(@PathVariable docEntry : Int, @PathVariable order2 : Int) {
        val order = ordersService.getById(docEntry).tryGetValue<OrderSales>()

        //Mesma guarda do carregamento: pedido cancelado/fechado ou sem linha aberta nao leva PATCH.
        CarregamentoService.vinculoDoPedido(order, order2.toString(), carregamentoService.linhasComDestino(listOf(docEntry)))?.let { ordersService.update(it, docEntry.toString()) }
    }


    @GetMapping("/findLoadOrders")
    fun findLoadOrders(@RequestParam("U_Ordem_Carregamento") U_Ordem_Carregamento: String): NextLink<OrderSales> {
        val result = ordersService.FindLoadOrders(U_Ordem_Carregamento) ?: NextLink(emptyList(), "")
        //Linhas de fatura de reserva vem so na 1a pagina; o front junta todas as paginas.
        return NextLink(CarregamentoService.padronizarDocDate(carregamentoService.preencherUsageName(result.content + carregamentoService.faturasDaOrdem(U_Ordem_Carregamento))), result.nextLink)
    }

    @PostMapping("/findAllLoadOrders")
    fun findAllLoadOrders(@RequestBody nextLink: String): NextLink<OrderSales> {
        val result = sqlQueriesService.nextLink(nextLink)!!.tryGetNextValues<OrderSales>()
        return NextLink(CarregamentoService.padronizarDocDate(carregamentoService.preencherUsageName(result.content)), result.nextLink)
    }

    @GetMapping("/searchLocality")
    fun searchLocalidade(@RequestParam("search") search: String): NextLink<Localidade> {
        val result = ordersService.SearchLocality(search)
        return result ?: NextLink(emptyList(), "")
    }
}
