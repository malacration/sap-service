package br.andrew.sap.schedules.desonerado

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.services.documents.CalculoDesoneradoPedido
import br.andrew.sap.services.documents.OrigemDesonerado
import br.andrew.sap.services.documents.QuotationsService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component


@Component
@ConditionalOnProperty(value = ["jobs.quotation"], havingValue = "true", matchIfMissing = true)
class QuotationCalculaDesoneradoSchedule(
    val calculo: CalculoDesoneradoPedido,
    val quotationService : QuotationsService,
    val impostos: ImpostosDesonerados) {

    val logger: Logger = LoggerFactory.getLogger(QuotationCalculaDesoneradoSchedule::class.java)
    internal val lote = LoteDesonerado(logger)

    @Scheduled(fixedDelay = 15000)
    fun execute() {
        val predicados = mutableListOf(
            Predicate("U_pedido_update", "1", Condicao.EQUAL),
            Predicate("DocDate", "2023-07-01", Condicao.GREAT),
            Predicate("DocumentStatus", "bost_Open", Condicao.EQUAL),
        )
        //so as filiais que calculam desonerado - as demais nem sao trazidas do SAP
        predicados.add(impostos.filtroFiliais())
        lote.rodar(quotationService, Filter(predicados)) { calculo.calcular(it, OrigemDesonerado.COTACAO, quotationService) }
    }
}
