package br.andrew.sap.schedules

import br.andrew.sap.controllers.integracao.RdStationController
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.telegram.TipoMensagem
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.documents.OrdersService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap


@Component
@ConditionalOnProperty(value =["rd.enable"], havingValue = "true", matchIfMissing = false)
class SendOrderToEventToRdStation(
    val controller : RdStationController,
    val ordersService: OrdersService,
    @Value("\${rd.consumidor-final:CLI0003676}") val consumidorFinal : String,
    @Value("\${rd.dias:10}") val dias : Long,
    @Value("\${rd.sap-id-filiais:2,4,11,17,18}") val filiais : List<Int>,
    val telegramRequestService: TelegramRequestService) {

    val logger: Logger = LoggerFactory.getLogger(SendOrderToEventToRdStation::class.java)



    @Scheduled(fixedDelay = 30000)
    fun execute() {
        val data = LocalDate.now().plusDays(-dias).toString()
        val predicados = mutableListOf(
            Predicate("DocDate", data, Condicao.GREAT),
            Predicate("U_rd_station", "null", Condicao.EQUAL),
            Predicate("CardCode", "CLI0003676", Condicao.NOT_EQUAL),
            Predicate("DocumentStatus", DocumentStatus.bost_Open,Condicao.EQUAL),
            Predicate("BPL_IDAssignedToInvoice", filiais, Condicao.IN),
        )
        //Todas as paginas: so com a primeira (20), os pedidos que o SAP recusa marcar ficariam na frente e os outros nunca seriam enviados.
        val pendentes = ordersService.getAll(OrderSales::class.java, Filter(predicados))
        falhas.keys.retainAll(pendentes.mapNotNull { it.docEntry }.toSet())
        pendentes.forEach(::enviar)
    }

    /**
     * O evento sai antes da marca, para nao se perder se algo cair no meio. Quando o SAP recusa a marca (ex.: pedido ja faturado em parte), o
     * pedido volta na proxima busca: o evento nao se repete, so a marca e tentada de novo, cada vez mais espacada.
     */
    private fun enviar(pedido: OrderSales) {
        val id = pedido.docEntry ?: return
        val anterior = falhas[id]
        if (anterior != null && agora().isBefore(anterior.proxima)) return
        var enviado = anterior?.enviado == true
        try {
            if (!enviado) controller.getByCodParceiro(pedido)
            enviado = true
            ordersService.update("{ \"U_rd_station\": \"yes\"}", "$id")
            falhas.remove(id)
            logger.info("Pedido - DocNum: ${pedido.docNum} - Enviado ao RdStation")
            avisar("Pedido - DocNum: ${pedido.docNum} - Enviado ao RdStation", TipoMensagem.eventos)
        } catch (e: Exception) {
            val vezes = (anterior?.vezes ?: 0) + 1
            falhas[id] = Falha(enviado, vezes, agora().plus(espera(vezes)))
            val oQue = if (enviado) "Pedido enviado ao RD-Station, mas o SAP recusou a marca de enviado" else "Erro ao enviar pedido para RD-Station"
            logger.error("$oQue - DocNum: ${pedido.docNum} - tentativa $vezes", e)
            //Um aviso quando comeca a falhar e outro se passar a falhar na marca: repetir a cada tentativa so esconde os outros erros.
            if (anterior == null || anterior.enviado != enviado) avisar("$oQue - DocNum: ${pedido.docNum}", TipoMensagem.erros)
        }
    }

    /** O Telegram fora do ar nao pode interromper os proximos pedidos nem contar como falha deste. */
    private fun avisar(texto: String, tipo: TipoMensagem) {
        runCatching { telegramRequestService.send(texto, tipo) }.onFailure { logger.warn("Aviso do RD-Station nao enviado: ${it.message}") }
    }

    private class Falha(val enviado: Boolean, val vezes: Int, val proxima: Instant)

    /** Por DocEntry, so nesta instancia: depois de reiniciar, o pedido que ainda nao aceita a marca envia o evento mais uma vez. */
    private val falhas = ConcurrentHashMap<Int, Falha>()

    internal var agora: () -> Instant = Instant::now

    /** 1, 2, 4, 8 e depois sempre 10 minutos: o pedido so e buscado enquanto esta aberto, uma espera longa perderia o evento. */
    private fun espera(vezes: Int): Duration = Duration.ofMinutes(minOf(10L, 1L shl minOf(vezes - 1, 4)))
}
