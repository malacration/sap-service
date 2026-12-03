package br.andrew.sap.infrastructure.configurations.softexpert

import br.andrew.sap.services.softexpert.soap.SoftExpertEndpoints
import br.andrew.sap.services.softexpert.soap.SoftExpertSoapClient
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriComponentsBuilder
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration


/**
 * Cliente SOAP do SoftExpert (substitui os stubs Apache Axis 1.4 gerados por WSDL2Java).
 * Mantem Basic auth com soft.expert.user/password e a regra de host de antes:
 * endereco padrao do WSDL, com o host trocado por soft.expert.host quando != "windson".
 * Validacao de certificado TLS padrao da JVM.
 */
@Configuration
class SoapConfig(val envrioment : SoftExpertEnvrioment) {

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
            .defaultHeaders { it.setBasicAuth(envrioment.user, envrioment.password, Charsets.UTF_8) }

    fun getUrl(initialUri : String): URI {
        val builder = UriComponentsBuilder.fromUriString(initialUri)
        if(envrioment.host != "windson")
            builder.host(envrioment.host)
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
