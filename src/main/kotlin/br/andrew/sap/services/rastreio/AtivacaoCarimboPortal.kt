package br.andrew.sap.services.rastreio

import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.documents.OrdersService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Liga o [CarimboPortal] quando o Service Layer reconhece os campos U_portal_*.
 *
 * Logo depois de criar um UDF o Service Layer pode seguir com o metadado velho, e mandar um campo que ele
 * nao conhece recusa o documento inteiro. Por isso a leitura de prova ($select dos campos) vem antes, e se
 * repete a cada 5 minutos enquanto estiver desligado. Agendador proprio porque jobs.scheduling.enabled=false desliga os
 * @Scheduled e o rastreio nao e uma rotina de integracao. `rastreio-portal.ativo=false` desliga tudo.
 */
@Component
@Profile("!test")
class AtivacaoCarimboPortal(
    private val pedidos: OrdersService,
    private val contratos: ContratoVendaFuturaService,
    identidade: IdentidadePortalService,
    @Value("\${rastreio-portal.ativo:true}") private val ativo: Boolean,
    @Value("\${venda-futura.zona-negocio:America/Porto_Velho}") zona: String,
) {
    private val logger = LoggerFactory.getLogger(AtivacaoCarimboPortal::class.java)

    init {
        CarimboPortal.resolver = identidade::resolver
        CarimboPortal.zona = ZoneId.of(zona)
    }

    @EventListener(ApplicationReadyEvent::class)
    fun iniciar() {
        if (!ativo) {
            logger.warn("Rastreio do usuario do portal desligado (rastreio-portal.ativo=false)")
            return
        }
        val agendador = Executors.newSingleThreadScheduledExecutor { Thread(it, "rastreio-portal").apply { isDaemon = true } }
        agendador.scheduleWithFixedDelay(::verificar, 0, 5, TimeUnit.MINUTES)
    }

    /** So consulta o SAP para o que esta desligado. Nunca lanca (o agendador pararia). */
    internal fun verificar() {
        mapOf(TipoCarimbo.DOCUMENTO to pedidos, TipoCarimbo.CONTRATO to contratos)
            .filterKeys { !CarimboPortal.ativo(it) }
            .forEach { (tipo, servico) ->
                try {
                    if (servico.reconheceCampos(CarimboPortal.CAMPOS)) {
                        CarimboPortal.ativar(tipo)
                        logger.info("Rastreio do usuario do portal ligado: {}", tipo)
                    } else
                        logger.warn("Rastreio do usuario do portal desligado em {}: o Service Layer ainda nao reconhece os campos U_portal_*. " +
                            "Confira fields.vf e, se os campos ja existem no SAP, reinicie o Service Layer", tipo)
                } catch (e: Exception) {
                    logger.warn("Rastreio do usuario do portal: falha ao conferir os campos de {}: {}", tipo, e.message)
                }
            }
    }
}
