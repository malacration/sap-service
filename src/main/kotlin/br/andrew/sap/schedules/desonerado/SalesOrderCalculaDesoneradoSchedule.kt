package br.andrew.sap.schedules.desonerado

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.services.documents.CalculoDesoneradoPedido
import br.andrew.sap.services.documents.OrdersService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component


@Component
@ConditionalOnProperty(value = ["jobs.desonerado.salesorder"], havingValue = "true", matchIfMissing = false)
class SalesOrderCalculaDesoneradoSchedule(
    val calculo: CalculoDesoneradoPedido,
    val ordersService: OrdersService,
    val impostos: ImpostosDesonerados) {

    val logger: Logger = LoggerFactory.getLogger(SalesOrderCalculaDesoneradoSchedule::class.java)

    internal val lote = LoteDesonerado(logger)

    @Scheduled(fixedDelay = 15000)
    fun execute() {
        val predicados = mutableListOf(
            Predicate("U_pedido_update", "1", Condicao.EQUAL),
            Predicate("DocDate", "2024-09-30", Condicao.GREAT),
            Predicate("DocumentStatus", "bost_Open", Condicao.EQUAL),
        )
        //so as filiais que calculam desonerado - as demais nem sao trazidas do SAP
        predicados.add(impostos.filtroFiliais())
        lote.rodar(ordersService, Filter(predicados), calculo::calcular)
    }
}
