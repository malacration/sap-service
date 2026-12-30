package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.payment.HandlePaymentTermsLines
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.partner.AddresType
import br.andrew.sap.model.self.vendafutura.ContratoParse
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.comercial.AvisoTipoFreteContratoService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.abstracts.sapSemResposta
import br.andrew.sap.services.bank.PaymentTermsTypesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.rastreio.CamposPortal
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.rastreio.IdentidadePortalService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

/**
 * Pedidos de venda futura que viram contrato e sao fechados. A v2 deixa de fora o pedido que ja
 * tem NF ou entrega (nao cancelada) gerada a partir dele: esse pedido seguiu o fluxo antigo, e
 * converter fecharia um pedido ja faturado e abriria um contrato para mercadoria ja entregue.
 *
 * Arquivo novo, e nao edicao da vendafutura-aberto.sql, porque a view e global na company: a
 * instancia antiga de producao roda esta mesma rotina e reescreve a v1 a cada boot, o que
 * desfaria o filtro em silencio. Ver src/main/resources/views/README.md.
 */
internal const val VIEW_PEDIDOS_VENDA_FUTURA_ABERTOS = "vendafutura-aberto-v2.sql"

@Component
@Profile("!test")
@ConditionalOnProperty(value = ["venda-futura.utilizacao"], matchIfMissing = false)
class VendaFuturaScheduled(
    protected val authService: AuthService,
    val sqlQueriesService: SqlQueriesService,
    val contratoService : ContratoVendaFuturaService,
    val paymentService : PaymentTermsTypesService,
    val adiantamentoService : DownPaymentService,
    val bankplus : BankPlusService,
    val orderService : OrdersService,
    val freteContratoService : FreteContratoService,
    val avisoTipoFrete : AvisoTipoFreteContratoService,
    val identidade : IdentidadePortalService,
    val historico : HistoricoContratoService,
    @Value("\${venda-futura.utilizacao:-1}") val idUtilizacao : Long,
    @Value("\${venda-futura.filiais:-2}") val filiais : List<Int>,
    @Value("\${venda-futura.carencia:7}") val carenciaDias : Int,
    protected val env: SapEnvrioment) {

    val logger: Logger = LoggerFactory.getLogger(VendaFuturaScheduled::class.java)


    /**
     * Um pedido que falha nao impede os outros: ele fica no log e a proxima rodada tenta de novo. As paginas sao todas lidas, senao
     * uma primeira pagina so de pedidos com erro esconderia os demais.
     */
    @Scheduled(fixedDelay = 30, timeUnit = TimeUnit.SECONDS)
    fun execute() {
        filiais.forEach { filial ->
            val abertos = try {
                sqlQueriesService.getAll<DocEntry>(VIEW_PEDIDOS_VENDA_FUTURA_ABERTOS, listOf(Parameter("utilizacao",idUtilizacao),
                    Parameter("filiais",filial), Parameter("startDate","2024-12-09")))
            } catch (e: Exception) {
                logger.error("Venda futura: falha ao buscar os pedidos sem contrato da filial $filial", e)
                listOf()
            }
            abertos.forEach {
                try {
                    criarContrato(it.DocEntry!!)
                } catch (e: Exception) {
                    logger.error("Venda futura: falha ao criar o contrato ou fechar o pedido (DocEntry ${it.DocEntry}) da filial $filial", e)
                }
            }
        }
    }

    private fun criarContrato(docEntryPedido: Int) {
        val pedidos = orderService.get(Filter("DocEntry",docEntryPedido,Condicao.EQUAL))
        val rastreio = criadores(pedidos.tryGetValues<CamposPortal>())
        pedidos.tryGetValues<Document>().forEachIndexed { indice, order ->
            val (localidade, regiao) = destinoDoPedido(order)
            // o schedule nao tem usuario: o contrato sai em nome de quem criou o pedido no portal
            val criador = rastreio.getOrNull(indice)
            val contrato = CarimboPortal.comCriador(criador) {
                contratoService.saveOnly(ContratoParse.parse(order, localidade, regiao))
            }
            historico.registrar(contrato.DocEntry, TipoEventoContrato.CRIADO,
                DocumentoEvento("ORDR", order.docEntry, order.docNum?.toIntOrNull()),
                valor = contrato.total(), detalhe = "Contrato criado a partir do pedido ${order.docNum}",
                autor = criador ?: HistoricoContratoService.SISTEMA)
            avisoTipoFrete.avisar(contrato)
            orderService.close(order.docEntry.toString())
        }
    }

    /** Quem criou cada pedido pelo portal (U_portal_criado_*). Falha aqui so deixa o contrato sem criador. */
    private fun criadores(campos: List<CamposPortal>): List<br.andrew.sap.model.authentication.IdentidadePortal?> =
        try {
            campos.map { identidade.criadorDe(it) }
        } catch (e: Exception) {
            logger.warn("contrato nasce sem o criador do portal: ${e.message}")
            listOf()
        }

    /**
     * Localidade de entrega negociada e a regiao que valia na assinatura.
     *
     * Best effort de proposito: falha aqui NAO pode impedir o contrato de nascer. Este schedule
     * roda a cada 30s e so fecha o pedido depois de salvar o contrato - propagar a excecao
     * deixaria o pedido preso num laco de erro por causa de cadastro de frete faltando. Sem
     * destino, o contrato nasce legado: a retirada segue normal e a troca tenta resolver pelo pedido se houver frete.
     *
     * A excecao e o SAP sem resposta: o cadastro pode estar certo e a falta passa sozinha. Nada foi gravado ainda, entao o
     * pedido fica aberto e a proxima rodada tenta de novo.
     */
    private fun destinoDoPedido(order: Document): Pair<Int?, String?> {
        return try {
            val filial = order.getBPL_IDAssignedToInvoice().toIntOrNull()
            val localidade = freteContratoService.localidadeDoEndereco(
                order.CardCode, order.shipToCode, AddresType.bo_ShipTo)
            localidade to freteContratoService.regiaoVigente(filial).Code
        } catch (e: Exception) {
            if (sapSemResposta(e)) throw e
            logger.warn("contrato do pedido ${order.docNum} nasce sem localidade de entrega: ${e.message}")
            null to null
        }
    }
}