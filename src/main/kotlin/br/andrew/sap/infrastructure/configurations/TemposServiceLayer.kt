package br.andrew.sap.infrastructure.configurations

import org.apache.hc.client5.http.HttpRoute
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager
import org.apache.hc.client5.http.io.ConnectionEndpoint
import org.apache.hc.client5.http.io.HttpClientConnectionManager
import org.apache.hc.client5.http.io.LeaseRequest
import org.apache.hc.core5.http.protocol.HttpContext
import org.apache.hc.core5.util.TimeValue
import org.apache.hc.core5.util.Timeout
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpMethod
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse
import org.springframework.stereotype.Component
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Diagnostico de lentidao do Service Layer: separa, por chamada, a espera por uma conexao livre, a abertura da
 * conexao, a resposta e a leitura do corpo. Registra as que levaram N ms ou mais (padrao 1000); 0 registra todas e -1 desliga.
 * So registra o caminho das chamadas /b1s/: o cliente e compartilhado com outras integracoes, e ha token na URL de algumas; os filtros
 * da consulta e as chaves dos registros ([CaminhoServiceLayer]) tambem ficam de fora. O painel do Grafana le estas linhas: mudar o texto
 * exige mudar as consultas dele.
 *
 * A linha so sai quando a chamada termina. Gravacao nao tem limite de tempo, entao a que passa de [avisoGravacaoMs] sem resposta ganha
 * um aviso, uma vez so.
 */
@Component
class TemposServiceLayer(@Value("\${sap.service.layer.tempo-minimo-ms:1000}") private val minimoMs: Long = 1000) : DisposableBean {

    private val logger = LoggerFactory.getLogger(TemposServiceLayer::class.java)
    private val atual = ThreadLocal<Medida>()

    val ligado get() = minimoMs >= 0

    internal var avisoGravacaoMs = 60_000L
    private val relogio = lazy {
        ScheduledThreadPoolExecutor(1) { Thread(it, "sl-gravacao-em-curso").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
    }

    private fun avisarSeDemorar(request: HttpRequest): ScheduledFuture<*>? {
        if (request.method == HttpMethod.GET) return null
        return relogio.value.schedule({
            logger.warn("Service Layer em curso: metodo {} caminho {} sem resposta ha {} ms", request.method,
                CaminhoServiceLayer.mascarar(request.uri.path), avisoGravacaoMs)
        }, avisoGravacaoMs, TimeUnit.MILLISECONDS)
    }

    override fun destroy() { if (relogio.isInitialized()) relogio.value.shutdownNow() }

    private class Medida(val inicio: Long = System.nanoTime()) {
        var espera = 0L
        var abertura = 0L
        var abertas = 0
        var conexoes = ""
    }

    val interceptor = ClientHttpRequestInterceptor { request, body, execution ->
        if (request.uri.path?.contains("/b1s/") != true) return@ClientHttpRequestInterceptor execution.execute(request, body)
        val medida = Medida()
        atual.set(medida)
        val aviso = avisarSeDemorar(request)
        val resposta = try {
            execution.execute(request, body)
        } catch (e: Exception) {
            registrar(request, e.javaClass.simpleName, medida, System.nanoTime())
            throw e
        } finally {
            aviso?.cancel(false)
            atual.remove()
        }
        Medido(resposta, request, medida)
    }

    /** O corpo so e lido depois do interceptor: a conta fecha quando o RestTemplate fecha a resposta. */
    private inner class Medido(
        private val resposta: ClientHttpResponse, private val request: HttpRequest, private val medida: Medida,
    ) : ClientHttpResponse by resposta {
        private val respondeu = System.nanoTime()
        private var fechada = false

        override fun close() {
            val status = if (fechada) "" else runCatching { resposta.statusCode.value().toString() }.getOrDefault("?")
            try { resposta.close() } finally {
                if (!fechada) registrar(request, status, medida, respondeu)
                fechada = true
            }
        }
    }

    /** O mesmo pool, com a espera e a abertura de conexao anotadas na chamada em curso da thread. */
    fun medir(pool: PoolingHttpClientConnectionManager): HttpClientConnectionManager = object : HttpClientConnectionManager by pool {
        override fun lease(id: String?, route: HttpRoute, requestTimeout: Timeout?, state: Any?): LeaseRequest {
            val pedido = pool.lease(id, route, requestTimeout, state)
            val medida = atual.get() ?: return pedido
            medida.conexoes = pool.getStats(route).toString()
            return object : LeaseRequest by pedido {
                override fun get(timeout: Timeout?): ConnectionEndpoint {
                    val inicio = System.nanoTime()
                    try { return pedido.get(timeout) } finally { medida.espera += System.nanoTime() - inicio }
                }
            }
        }

        override fun connect(endpoint: ConnectionEndpoint, connectTimeout: TimeValue?, context: HttpContext?) {
            val inicio = System.nanoTime()
            try { pool.connect(endpoint, connectTimeout, context) } finally {
                atual.get()?.let { it.abertura += System.nanoTime() - inicio; it.abertas++ }
            }
        }
    }

    /** [espera] = tempo parado porque outra thread ja renovava a sessao; [login] nulo = aproveitou a sessao dela. */
    fun sessao(espera: Long, login: Long?) {
        if (ligado && ms(espera + (login ?: 0)) >= minimoMs)
            logger.info("Service Layer sessao: espera pela trava {} ms, login {}", ms(espera), login?.let { "${ms(it)} ms" } ?: "de outra thread")
    }

    private fun registrar(request: HttpRequest, resultado: String, medida: Medida, respondeu: Long) {
        val fim = System.nanoTime()
        if (!ligado || ms(fim - medida.inicio) < minimoMs) return
        logger.info("Service Layer {} {} {}: total {} ms = espera por conexao {} + abrir conexao {} ({} novas) + resposta {} + corpo {}; conexoes {}",
            request.method, CaminhoServiceLayer.mascarar(request.uri.path), resultado, ms(fim - medida.inicio), ms(medida.espera), ms(medida.abertura), medida.abertas,
            ms(respondeu - medida.inicio - medida.espera - medida.abertura), ms(fim - respondeu), medida.conexoes)
    }

    private fun ms(nanos: Long) = nanos / 1_000_000
}
