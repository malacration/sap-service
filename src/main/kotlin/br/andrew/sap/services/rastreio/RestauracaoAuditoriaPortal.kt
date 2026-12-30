package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.configurations.CaminhoServiceLayer
import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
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
 * A gravacao e atomica: PATCH com If-Match = ETag da leitura. 412 (alguem gravou entre a leitura e o PATCH)
 * rele e reavalia uma vez; sem ETag nao grava nada (so loga): perder a auditoria antiga e melhor que
 * sobrescrever um carimbo novo.
 *
 * Sessao: so usa a sessao do Service Layer que ja esta valida ([AuthService.sessaoValidaSemEspera]); nunca faz
 * login, nunca invalida e nunca espera a trava do [AuthService], para nao disputar com o negocio. Sem sessao
 * valida, ou sessao recusada (401/403), pula com log.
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
            logger.error("Restauracao da auditoria do portal nao agendada para {}", registro(path, id), e)
        }
    }

    private fun registro(path: String, id: String) = CaminhoServiceLayer.mascarar("$path($id)")

    internal fun restaurar(path: String, id: String, guardados: Map<String, Any?>) {
        try {
            val session = authService.sessaoValidaSemEspera()
            if (session == null) {
                logger.warn("Auditoria do portal nao restaurada em {}: sem sessao valida do Service Layer agora " +
                    "(a restauracao nao faz login para nao disputar a trava com o negocio)", registro(path, id))
                return
            }
            val endpoint = "${env.host}$path($id)"
            repeat(TENTATIVAS) {
                val (atuais, etag) = ler(endpoint, session)
                val faltando = GRUPOS.flatMap { grupo ->
                    if (grupo.any { !vazio(atuais[it]) }) emptyList()
                    else grupo.filter { guardados[it] != null }.map { it to guardados[it] }
                }.toMap(LinkedHashMap())
                if (faltando.isEmpty()) return
                if (etag == null) {
                    logger.warn("Auditoria do portal nao restaurada em {}: o Service Layer nao devolveu ETag e sem " +
                        "If-Match a gravacao poderia sobrescrever um carimbo novo. Perdidos: {}", registro(path, id), faltando.keys)
                    return
                }
                if (gravarSeIgual(endpoint, session, etag, faltando)) {
                    logger.info("Auditoria do portal restaurada em {}: {}", registro(path, id), faltando.keys)
                    return
                }
            }
            logger.warn("Auditoria do portal nao restaurada em {}: o registro mudou entre a leitura e a gravacao " +
                "(412) {} vezes; o carimbo mais novo fica", registro(path, id), TENTATIVAS)
        } catch (e: HttpClientErrorException) {
            if (e.statusCode.value() == 401 || e.statusCode.value() == 403)
                logger.warn("Auditoria do portal nao restaurada em {}: sessao recusada pelo Service Layer ({})",
                    registro(path, id), e.statusCode.value())
            else logger.warn("Nao foi possivel restaurar os campos de auditoria do portal em {} apos o PUT sem U_portal_*",
                registro(path, id), e)
        } catch (e: Exception) {
            logger.warn("Nao foi possivel restaurar os campos de auditoria do portal em {} apos o PUT sem U_portal_*",
                registro(path, id), e)
        }
    }

    /** GET enxuto; se o $select vier sem ETag tenta o GET completo (mesmo padrao do vinculo do carregamento). */
    private fun ler(endpoint: String, session: Session): Pair<OData, String?> {
        val enxuto = get(URI.create("$endpoint?\$select=${CarimboPortal.CAMPOS.joinToString(",")}"), session)
        if (enxuto.headers.eTag != null) return (enxuto.body ?: OData()) to enxuto.headers.eTag
        val completo = get(URI.create(endpoint), session)
        return (completo.body ?: OData()) to completo.headers.eTag
    }

    private fun get(uri: URI, session: Session) =
        rest.exchange(RequestEntity.get(uri).header("cookie", session.cookieHeader()).build(), OData::class.java)

    /** PATCH com If-Match. false = 412: alguem gravou depois da leitura, nada foi gravado. */
    private fun gravarSeIgual(endpoint: String, session: Session, etag: String, campos: Map<String, Any?>): Boolean = try {
        rest.exchange(RequestEntity.patch(URI.create(endpoint))
            .contentType(MediaType.APPLICATION_JSON)
            .header("cookie", session.cookieHeader())
            .header("If-Match", etag)
            .body(campos), String::class.java)
        true
    } catch (e: HttpClientErrorException) {
        if (e.statusCode.value() == 412) false else throw e
    }

    private fun vazio(valor: Any?) = valor == null || (valor is String && valor.isBlank())

    private companion object {
        /** Leitura + PATCH condicional; a segunda tentativa e a unica releitura depois de um 412. */
        const val TENTATIVAS = 2
        val GRUPOS = listOf(CarimboPortal.CAMPOS - CarimboPortal.CAMPOS_ALTERADO.toSet(), CarimboPortal.CAMPOS_ALTERADO)
    }
}
