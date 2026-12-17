package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.model.self.vendafutura.CampoNovoVendaFutura
import br.andrew.sap.model.self.vendafutura.CamposNovosVendaFutura
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.structs.UserFieldsMDService
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Liga cada [CampoNovoVendaFutura] quando ele existe no SAP (UserFieldsMD) e, se tem [CampoNovoVendaFutura.entidadeSonda],
 * quando um $select dele no Service Layer responde 200 (metadado ja atualizado; 400 = ainda nao conhece).
 *
 * Confere no boot e a cada 5 minutos enquanto faltar algum, entao basta criar o campo (fields.vf=true) e, se
 * preciso, reiniciar o Service Layer: o portal liga sozinho, sem reboot. Agendador proprio, como o do rastreio,
 * porque jobs.scheduling.enabled=false desliga os @Scheduled. So leitura no SAP.
 */
@Component
@Profile("!test")
class SondaCamposNovosVendaFutura(
    private val camposUsuario: UserFieldsMDService,
    private val env: SapEnvrioment,
    private val restTemplate: RestTemplate,
    private val authService: AuthService,
) {
    private val log = LoggerFactory.getLogger(SondaCamposNovosVendaFutura::class.java)
    private var agendador: ScheduledExecutorService? = null

    init {
        // bean criado no refresh do contexto: antes dos schedules e do servidor HTTP
        CamposNovosVendaFutura.exigirConfirmacao()
    }

    /** Substituivel no teste: o Service Layer reconhece [propriedade] em [entidade]? */
    internal var reconhecidoNoServiceLayer: (entidade: String, propriedade: String) -> Boolean = ::selectNoServiceLayer

    @EventListener(ApplicationReadyEvent::class)
    fun iniciar() {
        agendador = Executors.newSingleThreadScheduledExecutor { Thread(it, "sonda-campos-vf").apply { isDaemon = true } }
            .also { it.scheduleWithFixedDelay(::verificar, 0, 5, TimeUnit.MINUTES) }
    }

    /** Nunca lanca (o agendador pararia). Com tudo ligado, para de consultar. */
    internal fun verificar() {
        CamposNovosVendaFutura.pendentes().forEach { campo ->
            try {
                if (disponivel(campo)) {
                    CamposNovosVendaFutura.ativar(campo)
                    log.info("Campo {}.{} confirmado no SAP: o portal passa a grava-lo", campo.tabela, campo.propriedade)
                } else
                    log.warn("Campo {}.{} ainda nao existe no SAP ou o Service Layer nao o reconhece: o portal grava sem ele. " +
                        "Confira fields.vf e, se o campo ja existe, reinicie o Service Layer", campo.tabela, campo.propriedade)
            } catch (e: Exception) {
                log.warn("Falha ao conferir o campo {}.{}: {}", campo.tabela, campo.propriedade, e.message)
            }
        }
        if (CamposNovosVendaFutura.pendentes().isEmpty()) agendador?.shutdown()
    }

    internal fun disponivel(campo: CampoNovoVendaFutura): Boolean {
        val existe = camposUsuario.get(Filter(mutableListOf(
            Predicate("Name", campo.nome, Condicao.EQUAL),
            Predicate("TableName", campo.tabela, Condicao.EQUAL),
        ))).tryGetValues<FieldMd>().isNotEmpty()
        return existe && (campo.entidadeSonda == null || reconhecidoNoServiceLayer(campo.entidadeSonda, campo.propriedade))
    }

    private fun selectNoServiceLayer(entidade: String, propriedade: String): Boolean = try {
        authService.executeWithValidSession(env.getLogin()) { session ->
            restTemplate.exchange(RequestEntity
                .get(env.host + "/b1s/v1/$entidade?\$select=DocEntry,$propriedade&\$top=1")
                .header("cookie", session.cookieHeader())
                .build(), String::class.java)
        }
        true
    } catch (e: HttpClientErrorException.BadRequest) {
        false
    }
}
