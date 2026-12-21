package br.andrew.sap.infrastructure.configurations

import br.andrew.sap.infrastructure.json.JacksonMappers
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.core5.util.Timeout
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.BasicHttpClientConnectionManager
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager
import org.apache.hc.client5.http.socket.ConnectionSocketFactory
import org.apache.hc.client5.http.socket.PlainConnectionSocketFactory
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactory
import org.apache.hc.core5.http.HttpStatus
import org.apache.hc.core5.http.config.Registry
import org.apache.hc.core5.http.config.RegistryBuilder
import org.apache.hc.core5.ssl.SSLContexts
import org.apache.hc.core5.ssl.TrustStrategy
import org.apache.hc.core5.util.TimeValue
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory
import org.springframework.web.client.RestTemplate
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.SSLContext


@Configuration
class RestTemplateConfig {

    @Bean
    fun restTemplate(): RestTemplate = criarRestTemplate()

    /** Independent pool and finite timeouts: the boot diagnostic must not hold shared SAP requests. */
    fun diagnosticoRestTemplate(connect: Duration = Duration.ofSeconds(5), read: Duration = Duration.ofSeconds(5)): RestTemplate =
        criarRestTemplate(connect, read)

    private fun criarRestTemplate(connect: Duration? = null, read: Duration? = null): RestTemplate {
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
        //HttpClient5 quando isso da NoHttpResponseException, mas PATCH/POST nao -
        //a excecao estoura direto pro chamador. Validar apos ociosidade elimina isso.
        connectionManager.setValidateAfterInactivity(TimeValue.ofSeconds(1))
        val httpClient = HttpClients.custom().setConnectionManager(connectionManager).build()

        val requestFactory = HttpComponentsClientHttpRequestFactory()
        requestFactory.httpClient = httpClient
        if (connect != null) requestFactory.setConnectionRequestTimeout(connect)
        if (read != null) requestFactory.setReadTimeout(read)
        return RestTemplate(JacksonMappers.restTemplateConverters()).also {
            it.requestFactory = requestFactory
            it.interceptors.add(LogRequisicaoComFalhaInterceptor())
        }
    }

}