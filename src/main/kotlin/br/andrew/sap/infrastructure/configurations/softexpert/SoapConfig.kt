package br.andrew.sap.infrastructure.configurations.softexpert

import br.andrew.sap.services.softexpert.soap.SoftExpertEndpoints
import br.andrew.sap.services.softexpert.soap.SoftExpertSoapClient
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriComponentsBuilder
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration


/**
 * Cliente SOAP do SoftExpert (substitui os stubs Apache Axis 1.4 gerados por WSDL2Java).
 *
 * Autenticacao (header padrao de toda requisicao, workflow e documento):
 * - `softexpert.api.authorization` preenchida: API key do API Gateway enviada crua em
 *   `Authorization: <valor>` (sem `Bearer`) e SEM HTTP Basic — um unico header `Authorization`.
 * - vazia: HTTP Basic com `soft.expert.user` / `soft.expert.password` (comportamento anterior).
 *
 * Endereco: o do WSDL, com o host trocado por `soft.expert.host` quando != "windson" (ver [getUrl]).
 * Validacao de certificado TLS padrao da JVM. Nem o RestClient nem o HttpClient do JDK logam
 * headers por padrao; nao ha interceptor de log neste builder.
 */
@Configuration
class SoapConfig(val envrioment : SoftExpertEnvrioment) {

    private val logger = LoggerFactory.getLogger(SoapConfig::class.java)

    private val apiKey: String? = envrioment.authorization.trim().ifEmpty { null }?.also {
        // Rejeita cedo (na subida) em vez de falhar em cada chamada; a mensagem nao ecoa o valor.
        require(it.none { c -> c == '\r' || c == '\n' }) {
            "softexpert.api.authorization contem quebra de linha; valor rejeitado (nao exibido)."
        }
    }

    init {
        if (apiKey != null)
            logger.info("SoftExpert SOAP: autenticacao por API key (softexpert.api.authorization) no header Authorization.")
        else
            logger.info("SoftExpert SOAP: autenticacao HTTP Basic (soft.expert.user/password); softexpert.api.authorization vazia.")
    }

    @Bean
    fun softExpertSoapClient(builder: RestClient.Builder): SoftExpertSoapClient =
        SoftExpertSoapClient(
            configure(builder).build(),
            SoftExpertEndpoints(
                workflow = getUrl(WORKFLOW_ADDRESS),
                document = getUrl(DOCUMENT_ADDRESS),
            )
        )

    /** Separado do build para os testes poderem trocar o request factory (MockRestServiceServer). */
    fun configure(builder: RestClient.Builder): RestClient.Builder =
        builder
            .requestFactory(JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build()
            ).also { it.setReadTimeout(READ_TIMEOUT) })
            .defaultHeaders { headers ->
                if (apiKey != null)
                    headers.set(HttpHeaders.AUTHORIZATION, apiKey)
                else
                    headers.setBasicAuth(envrioment.user, envrioment.password, Charsets.UTF_8)
            }

    /**
     * Endereco do WSDL com o host trocado por `soft.expert.host` (quando diferente de `windson`).
     * Aceita host puro (`rovema.softexpert.app`) ou URL (`https://rovema.softexpert.app`); da URL
     * usa so host e porta explicita — esquema (https) e path `/apigateway/...` vem sempre do WSDL.
     */
    fun getUrl(initialUri : String): URI {
        val builder = UriComponentsBuilder.fromUriString(initialUri)
        if(envrioment.host != "windson") {
            val host = envrioment.host.trim()
            if (host.contains("://")) {
                val uri = URI(host)
                // Nao ecoa o valor: uma URL pode trazer user:senha.
                requireNotNull(uri.host) { "soft.expert.host invalido: URL sem host." }
                builder.host(uri.host)
                if (uri.port != -1) builder.port(uri.port)
            } else {
                builder.host(host)
            }
        }
        return builder.build(true).toUri()
    }

    companion object {
        /** soap:address dos WSDLs em src/main/resources/wsdl. */
        const val WORKFLOW_ADDRESS = "https://se.gruporovema.com.br/apigateway/se/ws/wf_ws.php"
        const val DOCUMENT_ADDRESS = "https://se.gruporovema.com.br/apigateway/se/ws/dc_ws.php"

        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)
        /** newDocument2 envia o PDF em base64 no corpo: leitura generosa. */
        val READ_TIMEOUT: Duration = Duration.ofSeconds(60)
    }
}
