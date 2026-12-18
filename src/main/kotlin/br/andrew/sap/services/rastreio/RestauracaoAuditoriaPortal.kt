package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Component
import org.springframework.web.client.RestTemplate
import java.net.URI
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Devolve ao registro os U_portal_* que um PUT tipado omitiu (o PUT zera o campo omitido).
 *
 * Quando acontece: o [CarimboPortal] tira os campos do PUT do contrato com o carimbo desligado (kill switch
 * `rastreio-portal.ativo=false`, ou desligado depois de um no do Service Layer recusar os campos) e na nova
 * tentativa sem eles depois da recusa. O PUT pode cair num no que conhece os campos e apaga-los; esta classe
 * os grava de novo com um PATCH separado.
 *
 * Melhor esforco e fora do resultado do negocio: [agendar] so enfileira e nunca lanca; o trabalho roda numa
 * thread propria (fila limitada, descarte com log), com RestTemplate proprio de timeouts curtos (o bean
 * compartilhado nao tem timeout e nao e alterado). Assim a resposta da troca e a trava do contrato nunca
 * esperam a restauracao.
 *
 * So preenche o que esta vazio, por grupo (criado_* / alterado_*): le os campos atuais antes e, se outra
 * gravacao ja carimbou um grupo depois do PUT, aquele grupo fica como esta (o carimbo novo vence o antigo).
 */
@Component
class RestauracaoAuditoriaPortal internal constructor(
    private val env: SapEnvrioment,
    private val authService: AuthService,
    private val rest: RestTemplate,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) {
    @Autowired
    constructor(env: SapEnvrioment, authService: AuthService, config: RestTemplateConfig) :
        this(env, authService, config.diagnosticoRestTemplate(Duration.ofSeconds(5), Duration.ofSeconds(10)), Unit)

    private val logger = LoggerFactory.getLogger(RestauracaoAuditoriaPortal::class.java)

    /** Uma thread (mantem a ordem dos PUTs) e fila limitada: nunca segura o pedido nem acumula memoria. */
    internal var executor: Executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(200),
        { Thread(it, "restauracao-auditoria-portal").apply { isDaemon = true } },
        { _, _ -> logger.error("Restauracao da auditoria do portal: fila cheia, restauracao descartada") })

    /**
     * Enfileira a restauracao de [campos] (os U_portal_* guardados que o PUT omitiu) no registro [id] de
     * [path] (ex.: /b1s/v1/AR_CONTRATO_FUTURO). Nunca lanca.
     */
    fun agendar(path: String, id: String, campos: Map<String, Any?>) {
        try {
            val guardados = campos.filterValues { it != null }
            if (guardados.isEmpty()) return
            executor.execute { restaurar(path, id, guardados) }
        } catch (e: Exception) {
            logger.error("Restauracao da auditoria do portal nao agendada para {}({})", path, id, e)
        }
    }

    internal fun restaurar(path: String, id: String, guardados: Map<String, Any?>) {
        try {
            val endpoint = "${env.host}$path($id)"
            val atuais = authService.executeWithValidSession(env.getLogin()) { session ->
                rest.exchange(RequestEntity.get(URI.create("$endpoint?\$select=${CarimboPortal.CAMPOS.joinToString(",")}"))
                    .header("cookie", session.cookieHeader()).build(), OData::class.java).body
            } ?: OData()
            val faltando = GRUPOS.flatMap { grupo ->
                if (grupo.any { !vazio(atuais[it]) }) emptyList()
                else grupo.filter { guardados[it] != null }.map { it to guardados[it] }
            }.toMap(LinkedHashMap())
            if (faltando.isEmpty()) return
            authService.executeWithValidSession(env.getLogin()) { session ->
                rest.exchange(RequestEntity.patch(URI.create(endpoint))
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("cookie", session.cookieHeader())
                    .body(faltando), String::class.java)
            }
            logger.info("Auditoria do portal restaurada em {}({}): {}", path, id, faltando.keys)
        } catch (e: Exception) {
            logger.warn("Nao foi possivel restaurar os campos de auditoria do portal em {}({}) apos o PUT sem U_portal_*",
                path, id, e)
        }
    }

    private fun vazio(valor: Any?) = valor == null || (valor is String && valor.isBlank())

    private companion object {
        val GRUPOS = listOf(CarimboPortal.CAMPOS - CarimboPortal.CAMPOS_ALTERADO.toSet(), CarimboPortal.CAMPOS_ALTERADO)
    }
}
