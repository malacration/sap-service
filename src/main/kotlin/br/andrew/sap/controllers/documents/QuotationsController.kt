package br.andrew.sap.controllers.documents

import br.andrew.sap.controllers.comercial.AcessoContratoVendaFutura
import br.andrew.sap.infrastructure.WarehouseDefaultConfig
import br.andrew.sap.infrastructure.configurations.DistribuicaoCustoByBranchConfig
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.dto.AutorizacaoPendenteDto
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.Quotation
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.forca.PedidoVenda
import br.andrew.sap.model.sistema.TipoDocumentoAutorizacao
import br.andrew.sap.services.*
import br.andrew.sap.services.autorizacao.AutorizacaoService
import br.andrew.sap.services.autorizacao.RegraAutorizacaoService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.documents.DocumentForAngular
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.logistica.LocalidadeService
import br.andrew.sap.services.logistica.RegiaoService
import br.andrew.sap.services.pricing.ComissaoService
import br.andrew.sap.services.stock.ItemsService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import br.andrew.sap.services.integracao.TelegramRequestService

@RestController
@RequestMapping("quotation")
class QuotationsController(val quotationsService: QuotationsService,
                           val itemService : ItemsService,
                           val comissaoService: ComissaoService,
                           val telegramService : TelegramRequestService,
                           val applicationEventPublisher: ApplicationEventPublisher,
                           val businessPartnersService : BusinessPartnersService,
                           val regiaoService : RegiaoService,
    val localidadeService: LocalidadeService,
                           val regraAutorizacaoService: RegraAutorizacaoService,
                           val autorizacaoService: AutorizacaoService,
                           @Value("\${frete.manual:false}") private val freteManual: Boolean) {

    val logger = LoggerFactory.getLogger(QuotationsController::class.java)
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var descontoNoCabecalho: br.andrew.sap.services.documents.DescontoNoCabecalho
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var travaContrato: br.andrew.sap.services.comercial.TravaContratoVendaFutura
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var contratosVendaFutura: br.andrew.sap.services.comercial.ContratoVendaFuturaService

    @PostMapping("")
    fun save(@RequestBody cotacao : PedidoVenda): Any {
        val quotation = cotacao.getQuotation(itemService,comissaoService).also {
            it.usaBrenchDefaultWarehouse(WarehouseDefaultConfig.warehouses)
            it.setDistribuicaoCusto(DistribuicaoCustoByBranchConfig.distibucoesCustos)
        }
        descontoNoCabecalho.recusar(quotation)
        return quotationsService.save(quotation).tryGetValue<Document>().also {
            try{
                applicationEventPublisher.publishEvent(it)
            }catch (e : Exception){
                logger.error(e.message,e)
            }
        }
    }

    @PostMapping("angular")
    fun saveForAngular(@RequestBody pedido : Quotation, auth : Authentication): ResponseEntity<Any> {
        val contrato = pedido.U_venda_futura?.takeIf { it > 0 }
        if (contrato != null) AcessoContratoVendaFutura.exigirMovimentacao(contratosVendaFutura, contrato, auth)
        return if (contrato == null) saveForAngularSobTrava(pedido, auth, { }) { }
        else travaContrato.executar(contrato) { verificar ->
            val lido = autorizacaoService.exigirVendaPermitida(contrato, pedido.DocumentLines.map { it.ItemCode to it.Quantity })
            saveForAngularSobTrava(pedido, auth, verificar) { autorizacaoService.reabrirContrato(lido, verificar) }
        }
    }

    /** [reabrir]: volta o contrato para aberto, so quando a cotacao vai ser gravada; a retida para autorizacao nao mexe no status. */
    internal fun saveForAngularSobTrava(pedido: Quotation, auth: Authentication, verificar: () -> Unit,
                                        reabrir: () -> Unit): ResponseEntity<Any> {
        descontoNoCabecalho.recusar(pedido)
        val document = DocumentForAngular(freteManual).prepareToSave(pedido,itemService,businessPartnersService,regiaoService,localidadeService,auth)
        val motivo = regraAutorizacaoService.avaliar(document)
        if(motivo != null){
            verificar()
            val autorizacao = autorizacaoService.criar(
                TipoDocumentoAutorizacao.COTACAO, motivo, document, (auth as User).userName)
            return ResponseEntity.accepted().body(AutorizacaoPendenteDto(autorizacao.Code, motivo))
        }
        telegramService.send("Criando pedido pelo portal cliente")
        reabrir()
        verificar()
        return ResponseEntity.ok(quotationsService.save(document).tryGetValue<Document>().also {
            try{
                applicationEventPublisher.publishEvent(it)
            }catch (e : Exception){
                logger.error(e.message,e)
            }
        })
    }

    @GetMapping("")
    fun get(page : Pageable, auth : Authentication): ResponseEntity<Page<OrderSales>> {
        if(!(auth is User))
            return ResponseEntity.noContent().build()
        val predicados = mutableListOf<Predicate>(
            Predicate("SalesPersonCode",
                auth.codigoDoRecorte(),
                Condicao.EQUAL)
        )
        return ResponseEntity.ok(quotationsService
                .get(Filter(predicados), OrderBy(mapOf("DocEntry" to Order.DESC)), page)
                .tryGetPageValues<OrderSales>(page)
            )

    }

    @GetMapping("{id}")
    fun getById(@PathVariable id : String): OrderSales {
        return quotationsService.getById(id).tryGetValue<OrderSales>()
    }
}
