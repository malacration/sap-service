package br.andrew.sap.infrastructure.configurations

import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.config.TlsConfig
import org.apache.hc.client5.http.io.ConnectionEndpoint
import org.apache.hc.client5.http.io.HttpClientConnectionManager
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ConnectionRequestTimeoutException
import org.apache.hc.core5.http.protocol.HttpContext
import org.apache.hc.core5.util.TimeValue
import org.apache.hc.core5.util.Timeout
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse
import org.springframework.stereotype.Component
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * Limite de tempo de cada chamada ao Service Layer, pela classe dela. So /b1s/: BankPlus, UzziPay e Serasa usam o mesmo cliente e
 * seguem como estavam. Tudo em milissegundos; 0 = sem limite.
 *
 * O limite da resposta conta o tempo sem receber nada, nao o total: um anexo grande que continua chegando nao e cortado. Cortar uma
 * gravacao nao a desfaz, por isso gravacao e lote saem sem limite, e chamada desconhecida conta como gravacao.
 *
 * A chamada cortada nao volta sozinha. A repeticao de leitura ([RepeticaoLeituraServiceLayer]) corre dentro do prazo da original: quando
 * ele vence, a repeticao em curso e cancelada e a falha sai. O pior caso de uma leitura e vaga + conexao + leitura.
 */
@Component
class PrazosServiceLayer(
    @Value("\${sap.service.layer.prazo.conexao-ms:5000}") private val conexaoMs: Long = 5_000,
    @Value("\${sap.service.layer.prazo.vaga-ms:15000}") private val vagaMs: Long = 15_000,
    @Value("\${sap.service.layer.prazo.login-ms:15000}") private val loginMs: Long = 15_000,
    @Value("\${sap.service.layer.prazo.leitura-ms:30000}") private val leituraMs: Long = 30_000,
    @Value("\${sap.service.layer.prazo.leitura-longa-ms:120000}") private val leituraLongaMs: Long = 120_000,
    @Value("\${sap.service.layer.prazo.gravacao-ms:0}") private val gravacaoMs: Long = 0,
    @Value("\${sap.service.layer.prazo.lote-ms:0}") private val loteMs: Long = 0,
) {
    init {
        mapOf("conexao" to conexaoMs, "vaga" to vagaMs, "login" to loginMs, "leitura" to leituraMs, "leitura-longa" to leituraLongaMs,
            "gravacao" to gravacaoMs, "lote" to loteMs).forEach { (nome, ms) ->
            require(ms >= 0) { "sap.service.layer.prazo.$nome-ms deve ser 0 ou mais (recebido: $ms)" }
        }
    }

    private val logger = LoggerFactory.getLogger(PrazosServiceLayer::class.java)

    enum class Classe(val rotulo: String) {
        LOGIN("login"), LOTE("lote"), LEITURA_LONGA("leitura-longa"), LEITURA("leitura"), GRAVACAO("gravacao")
    }

    private fun limite(classe: Classe) = when (classe) {
        Classe.LOGIN -> loginMs
        Classe.LOTE -> loteMs
        Classe.LEITURA_LONGA -> leituraLongaMs
        Classe.LEITURA -> leituraMs
        Classe.GRAVACAO -> gravacaoMs
    }

    /** O cliente HTTP chama a cada requisicao criada, antes de enviar. */
    fun aplicar(requisicao: ClassicHttpRequest) {
        val caminho = runCatching { requisicao.uri.path }.getOrNull() ?: return
        if (requisicao !is HttpUriRequestBase || SERVICE_LAYER !in caminho) return
        requisicao.config = RequestConfig.custom()
            .setConnectTimeout(espera(conexaoMs))
            .setConnectionRequestTimeout(espera(vagaMs))
            // sempre explicito, inclusive o 0: a conexao reaproveitada nao pode trazer o limite da chamada anterior
            .setResponseTimeout(Timeout.ofMilliseconds(limite(classe(requisicao.method, caminho))))
            .build()
    }

    /** O https tambem conversa ao abrir a conexao, e o limite de conexao da biblioteca nao cobre essa parte. */
    fun tls(): TlsConfig = TlsConfig.custom().setHandshakeTimeout(espera(conexaoMs)).build()

    /** Tempo esgotado ao abrir a conexao, em qualquer parte dela, sai como falha de conexao: nada foi enviado. */
    fun vigiar(conexoes: HttpClientConnectionManager): HttpClientConnectionManager = object : HttpClientConnectionManager by conexoes {
        override fun connect(endpoint: ConnectionEndpoint, connectTimeout: TimeValue?, context: HttpContext?) = try {
            conexoes.connect(endpoint, connectTimeout, context)
        } catch (e: SocketTimeoutException) {
            throw e as? ConnectTimeoutException ?: ConnectTimeoutException("Tempo esgotado ao abrir a conexao: ${e.message}").apply { initCause(e) }
        }
    }

    val interceptor = ClientHttpRequestInterceptor { request, body, execution ->
        if (request.uri.path?.contains(SERVICE_LAYER) != true) return@ClientHttpRequestInterceptor execution.execute(request, body)
        val inicio = System.nanoTime()
        val resposta = try { execution.execute(request, body) } catch (e: IOException) {
            registrar(request, e, inicio, "resposta")
            throw e
        }
        Vigiada(resposta, request, inicio)
    }

    /** O corpo so e lido depois do interceptor, e tambem pode parar no meio. */
    private inner class Vigiada(private val resposta: ClientHttpResponse, private val request: HttpRequest, private val inicio: Long) :
        ClientHttpResponse by resposta {
        private val corpo by lazy {
            object : FilterInputStream(resposta.body) {
                override fun read() = vigiar { super.read() }
                override fun read(b: ByteArray, off: Int, len: Int) = vigiar { super.read(b, off, len) }
            }
        }

        override fun getBody(): InputStream = corpo

        private inline fun <T> vigiar(ler: () -> T): T = try { ler() } catch (e: SocketTimeoutException) {
            registrar(request, e, inicio, "corpo")
            throw e
        }
    }

    /** O painel do Grafana le esta linha: mudar o texto exige mudar as consultas dele. */
    private fun registrar(request: HttpRequest, e: IOException, inicio: Long, aoLer: String) {
        if (e !is InterruptedIOException) return
        val metodo = request.method.name()
        val classe = classe(metodo, request.uri.path)
        val (fase, limite) = when (e) {
            is ConnectionRequestTimeoutException -> "vaga" to vagaMs
            is ConnectTimeoutException -> "conexao" to conexaoMs
            is SocketTimeoutException -> aoLer to limite(classe)
            else -> return
        }
        val gravacao = classe == Classe.GRAVACAO || classe == Classe.LOTE
        logger.warn("Service Layer cortada: classe {} metodo {} caminho {} limite {} ms tempo {} ms fase {}{}", classe.rotulo, metodo,
            CaminhoServiceLayer.mascarar(request.uri.path), limite, (System.nanoTime() - inicio) / 1_000_000, fase,
            if (!gravacao) "" else if (fase == "vaga" || fase == "conexao") " (nada foi enviado)" else " (resultado incerto)")
    }

    companion object {
        private const val SERVICE_LAYER = "/b1s/"
        private val RECURSO = Regex("/b1s/v\\d+/([^/(?]+)")
        private val ESTRUTURA = setOf("\$batch", "UserTablesMD", "UserFieldsMD", "UserObjectsMD", "UserKeysMD")
        private val LONGAS = setOf("SQLQueries", "Attachments2", "\$crossjoin")
        /** Aqui o 0 da biblioteca e "nao espere nada"; um dia equivale a sem limite. */
        private val SEM_LIMITE = Timeout.ofDays(1)

        private fun espera(ms: Long) = if (ms == 0L) SEM_LIMITE else Timeout.ofMilliseconds(ms)

        internal fun classe(metodo: String, caminho: String): Classe {
            val recurso = RECURSO.find(caminho)?.groupValues?.get(1)
            val leitura = metodo == "GET"
            return when {
                metodo == "POST" && recurso == "Login" -> Classe.LOGIN
                leitura && recurso in LONGAS -> Classe.LEITURA_LONGA
                leitura -> Classe.LEITURA
                recurso in ESTRUTURA -> Classe.LOTE
                else -> Classe.GRAVACAO
            }
        }
    }
}
