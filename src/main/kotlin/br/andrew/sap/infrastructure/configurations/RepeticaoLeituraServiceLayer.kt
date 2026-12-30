package br.andrew.sap.infrastructure.configurations

import org.apache.hc.core5.concurrent.Cancellable
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpMethod
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestExecution
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse
import org.springframework.stereotype.Component
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * O Service Layer as vezes prende uma leitura por 6 a 8 s enquanto responde as outras, e a mesma leitura repetida costuma voltar no
 * tempo normal. Um GET sem resposta em [esperaMs] e pedido mais uma vez e vale quem responder primeiro; o outro e cancelado.
 * A repeticao tambem pode ficar presa: sem resposta em [limiteMs] ela e cancelada, devolve a vaga e a conexao, e a leitura ganha
 * outra, ate [porLeitura] no total. A original nunca e cancelada por tempo.
 *
 * So GET de /b1s/: leitura nao grava, entao repetir nao duplica nada. Login, gravacao e outras integracoes nunca passam por aqui.
 * A chamada original segue na thread de quem chamou; sem demora, nada muda. Para nao tirar conexao das outras chamadas, no maximo
 * [simultaneas] repeticoes ao mesmo tempo, e nenhuma se nao sobrar conexao livre alem da que ela usaria ([haFolga]). Quem nao pode
 * repetir na hora espera a vez enquanto a original nao responde.
 */
@Component
class RepeticaoLeituraServiceLayer(
    @Value("\${sap.service.layer.repetir-leitura-ms:700}") private val esperaMs: Long = 700,
    @Value("\${sap.service.layer.repeticoes-simultaneas:4}") simultaneas: Int = 4,
    @Value("\${sap.service.layer.limite-repeticao-ms:1000}") private val limiteMs: Long = 1000,
    @Value("\${sap.service.layer.repeticoes-por-leitura:2}") private val porLeitura: Int = 2,
) : DisposableBean {
    init {
        require(simultaneas >= 1) { "sap.service.layer.repeticoes-simultaneas deve ser 1 ou mais (recebido: $simultaneas)" }
        require(porLeitura >= 1) { "sap.service.layer.repeticoes-por-leitura deve ser 1 ou mais (recebido: $porLeitura)" }
    }

    private val logger = LoggerFactory.getLogger(RepeticaoLeituraServiceLayer::class.java)
    private val vagas = Semaphore(simultaneas, true)
    private val relogio = ScheduledThreadPoolExecutor(1) { Thread(it, "sl-repeticao").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }

    val ligada get() = esperaMs > 0

    internal var haFolga: () -> Boolean = { true }

    /** O cliente HTTP avisa aqui cada requisicao que cria na thread, para poder ser cancelada pela outra. */
    private val criada = ThreadLocal<Tentativa>()
    fun aoCriar(requisicao: Any) { if (requisicao is Cancellable) criada.get()?.requisicao(requisicao) }

    private class Tentativa {
        private var requisicao: Cancellable? = null
        private var cancelada = false
        private var respondida = false
        private var expirada = false
        @Synchronized fun requisicao(nova: Cancellable) { requisicao = nova; if (cancelada) nova.cancel() }
        @Synchronized fun cancelar() { cancelada = true; requisicao?.cancel() }
        /** Depois que a resposta comecou a chegar o limite nao vale mais: cancelar cortaria o corpo. */
        @Synchronized fun expirar() { if (!respondida) { expirada = true; cancelar() } }
        /** Falso = o limite venceu antes. */
        @Synchronized fun respondeu(): Boolean { respondida = true; return !expirada }
    }

    private class Corrida {
        val original = Tentativa()
        private var repeticao: Tentativa? = null
        /** Nulo enquanto ninguem respondeu. */
        val vencedora = AtomicReference<Tentativa?>()
        @Volatile var resposta: ClientHttpResponse? = null
        /** Nulo = ja ha resposta, nao cabe repetir. */
        @Synchronized fun novaRepeticao() = if (vencedora.get() != null) null else Tentativa().also { repeticao = it }
        @Synchronized fun cancelarRepeticao() { repeticao?.cancelar() }
    }

    val interceptor = ClientHttpRequestInterceptor { request, body, execution ->
        if (request.method != HttpMethod.GET || request.uri.path?.contains("/b1s/") != true) execution.execute(request, body)
        else disputar(request, body, execution)
    }

    private fun disputar(request: HttpRequest, body: ByteArray, execution: ClientHttpRequestExecution): ClientHttpResponse {
        val corrida = Corrida()
        val agendada = relogio.schedule({
            Thread.ofVirtual().name("sl-repeticao-leitura").start { repetir(corrida, request, body, execution) }
        }, esperaMs, TimeUnit.MILLISECONDS)
        try {
            val resposta = try { executar(corrida.original, request, body, execution) } catch (e: Exception) {
                // a falha de verdade sai como sempre; a do cancelamento da lugar a resposta da repeticao
                if (corrida.vencedora.compareAndSet(null, corrida.original)) throw e
                return corrida.resposta!!
            }
            if (corrida.vencedora.compareAndSet(null, corrida.original)) return resposta
            runCatching { resposta.close() }
            return corrida.resposta!!
        } finally {
            agendada.cancel(false)
            if (corrida.vencedora.get() === corrida.original) corrida.cancelarRepeticao()
        }
    }

    private fun repetir(corrida: Corrida, request: HttpRequest, body: ByteArray, execution: ClientHttpRequestExecution) {
        val caminho = CaminhoServiceLayer.mascarar(request.uri.path)
        for (vez in 1..porLeitura) {
            if (!esperarVaga(corrida, caminho, vez)) return
            try { if (!tentar(corrida, vez, request, body, execution)) return } finally { vagas.release() }
        }
    }

    /**
     * Espera a vez enquanto a original nao responde: a vaga pode abrir logo depois. O semaforo e justo, entao quem acabou de devolver
     * a sua entra no fim da fila. Verdadeiro = a vaga foi tomada, quem chama a devolve.
     */
    private fun esperarVaga(corrida: Corrida, caminho: String?, vez: Int): Boolean {
        val inicio = System.nanoTime()
        var motivo: String? = null
        while (corrida.vencedora.get() == null) {
            if (!vagas.tryAcquire(ESPERA_VAGA_MS, TimeUnit.MILLISECONDS)) { motivo = "ja ha outras repeticoes em curso"; continue }
            if (corrida.vencedora.get() == null && haFolga()) {
                logger.info("Service Layer GET {}: sem resposta, repetindo (vez {}, {} ms esperando vaga)", caminho, vez, desde(inicio))
                return true
            }
            vagas.release()
            motivo = "sem conexao livre de sobra"
            Thread.sleep(ESPERA_VAGA_MS)
        }
        if (motivo != null) logger.info("Service Layer GET {}: nao repetida (vez {}): {}", caminho, vez, motivo)
        return false
    }

    /** Verdadeiro = a repeticao tambem ficou sem resposta e foi cancelada: cabe outra. */
    private fun tentar(corrida: Corrida, vez: Int, request: HttpRequest, body: ByteArray, execution: ClientHttpRequestExecution): Boolean {
        val caminho = CaminhoServiceLayer.mascarar(request.uri.path)
        val repeticao = corrida.novaRepeticao() ?: return false
        val limite = if (limiteMs > 0) relogio.schedule({ repeticao.expirar() }, limiteMs, TimeUnit.MILLISECONDS) else null
        val inicio = System.nanoTime()
        try {
            val resposta = executar(repeticao, request, body, execution)
            if (!repeticao.respondeu()) { resposta.close(); return expirou(corrida, caminho, vez) }
            // erro na repeticao nao decide nada: a original ainda pode responder
            val vale = runCatching { resposta.statusCode.is2xxSuccessful }.getOrDefault(false)
            corrida.resposta = resposta
            if (!vale || !corrida.vencedora.compareAndSet(null, repeticao)) {
                resposta.close()
                return false
            }
            corrida.original.cancelar()
            logger.info("Service Layer GET {}: a repeticao respondeu primeiro, em {} ms (vez {})", caminho, desde(inicio), vez)
            return false
        } catch (e: Exception) {
            if (!repeticao.respondeu()) return expirou(corrida, caminho, vez)
            if (corrida.vencedora.get() == null) logger.info("Service Layer GET {}: a repeticao falhou ({}); segue a original", caminho, e.javaClass.simpleName)
            return false
        } finally {
            limite?.cancel(false)
        }
    }

    private fun expirou(corrida: Corrida, caminho: String?, vez: Int): Boolean {
        if (corrida.vencedora.get() != null) return false
        logger.info("Service Layer GET {}: repeticao cancelada sem resposta em {} ms (vez {})", caminho, limiteMs, vez)
        return true
    }

    private fun desde(inicio: Long) = (System.nanoTime() - inicio) / 1_000_000

    private fun executar(tentativa: Tentativa, request: HttpRequest, body: ByteArray, execution: ClientHttpRequestExecution): ClientHttpResponse {
        criada.set(tentativa)
        try { return execution.execute(request, body) } finally { criada.remove() }
    }

    override fun destroy() { relogio.shutdownNow() }

    private companion object {
        const val ESPERA_VAGA_MS = 50L
    }
}
