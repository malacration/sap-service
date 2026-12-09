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
        // Valida o valor inteiro na subida: um caractere invalido so estouraria na chamada, e o JDK
        // poe o valor completo do header na mensagem da excecao (que vai para log e Telegram).
        // A mensagem daqui nao ecoa o valor nem a posicao.
        require(it.all(::isHeaderValueChar)) {
            "softexpert.api.authorization contem caractere invalido para header HTTP; valor rejeitado (nao exibido)."
        }
    }

    init {
        // Antes de criar o HttpClient: os diagnosticos do JDK logariam o header Authorization.
        JdkHttpClientDiagnostics.requireDisabled()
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
        if (envrioment.host == "windson")
            return UriComponentsBuilder.fromUriString(initialUri).build(true).toUri()
        // soft.expert.host pode trazer user:senha (https://user:senha@host). As excecoes de parse
        // (URISyntaxException, "Invalid character ... for HOST in <valor>") ecoam o valor inteiro:
        // sao descartadas, sem virar causa, e a mensagem nao exibe o valor.
        val uri = try {
            val builder = UriComponentsBuilder.fromUriString(initialUri)
            val host = envrioment.host.trim()
            if (host.contains("://")) {
                val parsed = URI(host)
                builder.host(parsed.host ?: throw IllegalArgumentException())
                if (parsed.port != -1) builder.port(parsed.port)
            } else {
                builder.host(host)
            }
            builder.build(true).toUri()
        } catch (e: Exception) {
            null
        }
        return requireNotNull(uri) { "soft.expert.host invalido (valor nao exibido): use um host ou https://host[:porta]." }
    }

    companion object {
        /**
         * Caractere permitido no valor do header `Authorization`: ASCII visivel ou espaco
         * (field-vchar / SP da RFC 9110). Exclui CR/LF (injecao de header), TAB (alterado no
         * transporte), os demais controles e nao-ASCII, que o HttpClient do JDK rejeitaria na chamada.
         */
        fun isHeaderValueChar(c: Char): Boolean = c in '\u0021'..'\u007e' || c == ' '

        /** soap:address dos WSDLs em src/main/resources/wsdl. */
        const val WORKFLOW_ADDRESS = "https://se.gruporovema.com.br/apigateway/se/ws/wf_ws.php"
        const val DOCUMENT_ADDRESS = "https://se.gruporovema.com.br/apigateway/se/ws/dc_ws.php"

        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)
        /** newDocument2 envia o PDF em base64 no corpo: leitura generosa. */
        val READ_TIMEOUT: Duration = Duration.ofSeconds(60)
    }
}
