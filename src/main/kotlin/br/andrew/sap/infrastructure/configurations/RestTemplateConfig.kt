package br.andrew.sap.infrastructure.configurations

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sistema.SapEnvrioment
import org.apache.hc.client5.http.HttpRoute
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.config.TlsConfig
import org.apache.hc.core5.util.Timeout
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.BasicHttpClientConnectionManager
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager
import org.apache.hc.client5.http.socket.ConnectionSocketFactory
import org.apache.hc.client5.http.socket.PlainConnectionSocketFactory
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactory
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.HttpRequest
import org.apache.hc.core5.http.HttpResponse
import org.apache.hc.core5.http.HttpStatus
import org.apache.hc.core5.http.config.Registry
import org.apache.hc.core5.http.config.RegistryBuilder
import org.apache.hc.core5.http.protocol.HttpContext
import org.apache.hc.core5.http.protocol.HttpCoreContext
import org.apache.hc.core5.ssl.SSLContexts
import org.apache.hc.core5.ssl.TrustStrategy
import org.apache.hc.core5.util.TimeValue
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory
import org.springframework.web.client.RestTemplate
import java.io.IOException
import java.net.URI
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.SSLContext


@Configuration
class RestTemplateConfig {

    /** [conexoes] = chamadas simultaneas ao Service Layer; as demais esperam uma conexao livre. Os outros servidores seguem com 5. */
    @Bean
    fun restTemplate(env: SapEnvrioment, tempos: TemposServiceLayer, repeticao: RepeticaoLeituraServiceLayer, prazos: PrazosServiceLayer,
                     @Value("\${sap.service.layer.conexoes:20}") conexoes: Int): RestTemplate {
        require(conexoes >= 1) { "sap.service.layer.conexoes deve ser 1 ou mais (recebido: $conexoes)" }
        return criarRestTemplate(tempos = tempos, repeticao = repeticao, prazos = prazos) { pool ->
            rota(env.host)?.let {
                val tls = prazos.tls()
                pool.setTlsConfigResolver { servidor -> if (servidor == it.targetHost) tls else TlsConfig.DEFAULT }
                pool.setMaxPerRoute(it, conexoes)
                repeticao.haFolga = { pool.getStats(it).run { pending == 0 && leased + 2 <= max } }
            }
            pool.maxTotal = CONEXOES_OUTROS_SERVIDORES + conexoes
        }
    }

    /** Independent pool and finite timeouts: whoever uses it neither holds the shared SAP requests nor waits forever. */
    fun diagnosticoRestTemplate(connect: Duration = Duration.ofSeconds(5), read: Duration = Duration.ofSeconds(5)): RestTemplate =
        criarRestTemplate(connect, read)

    fun uzziPayRestTemplate(): RestTemplate =
        criarRestTemplate(Duration.ofSeconds(5), Duration.ofSeconds(15), repetirTransporte = false)

    private fun criarRestTemplate(connect: Duration? = null, read: Duration? = null, tempos: TemposServiceLayer? = null,
                                  repeticao: RepeticaoLeituraServiceLayer? = null,
                                  prazos: PrazosServiceLayer? = null,
                                  repetirTransporte: Boolean = true,
                                  ajustar: (PoolingHttpClientConnectionManager) -> Unit = {}): RestTemplate {
        val acceptingTrustStrategy = TrustStrategy { cert: Array<X509Certificate?>?, authType: String? -> true }
        val sslContext: SSLContext = SSLContexts.custom()
                .loadTrustMaterial(null, acceptingTrustStrategy)
                .build()
        val sslsf = SSLConnectionSocketFactory(sslContext, NoopHostnameVerifier.INSTANCE)
        val socketFactoryRegistry: Registry<ConnectionSocketFactory> = RegistryBuilder.create<ConnectionSocketFactory>()
                .register("https", sslsf)
                .register("http", PlainConnectionSocketFactory())
                .build()
        val connectionManager = PoolingHttpClientConnectionManager(socketFactoryRegistry)
        if (connect != null && read != null) connectionManager.setDefaultConnectionConfig(
            ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(connect.toMillis()))
                .setSocketTimeout(Timeout.ofMilliseconds(read.toMillis()))
                .build())
        //sem isso, uma conexao do pool que morreu ociosa (ex.: tunel SSH derrubando
        //silenciosamente) e reusada as cegas. GET e retentado automaticamente pelo
        //HttpClient5 quando isso da NoHttpResponseException, mas gravacao nao (RepeteSoLeitura) -
        //a excecao estoura direto pro chamador. Validar apos ociosidade elimina isso.
        connectionManager.setValidateAfterInactivity(TimeValue.ofSeconds(1))
        ajustar(connectionManager)
        val medidor = tempos?.takeIf { it.ligado }
        val medido = medidor?.medir(connectionManager) ?: connectionManager
        val clientBuilder = HttpClients.custom()
            .setConnectionManager(prazos?.vigiar(medido) ?: medido)
        if (repetirTransporte) clientBuilder.setRetryStrategy(RepeteSoLeitura)
        else clientBuilder.disableAutomaticRetries()
        val httpClient = clientBuilder.build()

        val repetidor = repeticao?.takeIf { it.ligada }
        val requestFactory = object : HttpComponentsClientHttpRequestFactory() {
            override fun postProcessHttpRequest(request: ClassicHttpRequest) {
                prazos?.aplicar(request)
                repetidor?.aoCriar(request)
            }
        }
        requestFactory.httpClient = httpClient
        if (connect != null) requestFactory.setConnectionRequestTimeout(connect)
        if (read != null) requestFactory.setReadTimeout(read)
        return RestTemplate(JacksonMappers.restTemplateConverters()).also {
            it.requestFactory = requestFactory
            // por fora do medidor: cada tentativa e medida sozinha, na thread em que roda
            if (repetidor != null) it.interceptors.add(repetidor.interceptor)
            if (prazos != null) it.interceptors.add(prazos.interceptor)
            if (medidor != null) it.interceptors.add(medidor.interceptor)
            it.interceptors.add(LogRequisicaoComFalhaInterceptor())
        }
    }

    /** A rota como o cliente a monta, com a porta sempre explicita. Endereco invalido nao impede a aplicacao de subir: falha so ao chamar. */
    private fun rota(endereco: String): HttpRoute? = try {
        val uri = URI(endereco)
        val https = uri.scheme.equals("https", ignoreCase = true)
        HttpRoute(HttpHost(uri.scheme, uri.host, if (uri.port > 0) uri.port else if (https) 443 else 80), null, https)
    } catch (e: Exception) {
        LoggerFactory.getLogger(javaClass).warn("sap.service.layer.url invalida: sap.service.layer.conexoes ignorado", e)
        null
    }

    /**
     * A biblioteca reenvia sozinha qualquer metodo depois de um 503 ou 429, e PUT e DELETE depois de uma queda. Numa gravacao isso pode
     * duplicar, e a falha da segunda tentativa esconderia que a primeira chegou ao SAP. Vale para todo servidor deste cliente.
     */
    private object RepeteSoLeitura : DefaultHttpRequestRetryStrategy() {
        private fun leitura(request: HttpRequest?) = request?.method == "GET" || request?.method == "HEAD"
        override fun retryRequest(request: HttpRequest, exception: IOException, vez: Int, context: HttpContext) =
            leitura(request) && super.retryRequest(request, exception, vez, context)
        override fun retryRequest(response: HttpResponse, vez: Int, context: HttpContext) =
            leitura(HttpCoreContext.cast(context).request) && super.retryRequest(response, vez, context)
    }

    private companion object {
        /** Com as 5 do Service Layer, os 25 no total que a biblioteca ja usava. */
        const val CONEXOES_OUTROS_SERVIDORES = 20
    }

}
