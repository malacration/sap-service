package br.andrew.sap.infrastructure.configurations.softexpert

import br.andrew.sap.services.softexpert.soap.NewWorkflowEditDataRequest
import br.andrew.sap.services.softexpert.soap.SoftExpertEndpoints
import br.andrew.sap.services.softexpert.soap.SoftExpertSoapClient
import com.sun.net.httpserver.HttpServer
import org.springframework.http.HttpHeaders
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.net.InetSocketAddress
import java.net.URI
import kotlin.system.exitProcess

/**
 * Executado em JVM separada por [JdkHttpClientDiagnosticsTest] (os diagnosticos do HttpClient do
 * JDK sao lidos uma vez por JVM). Args: modo (`key`, `basic`, `raw`) e o valor do Authorization.
 * Sai com 0 se a requisicao foi enviada e 2 se SoapConfig recusou subir.
 */
object JdkDiagnosticsProbe {

    @JvmStatic
    fun main(args: Array<String>) {
        val (mode, secret) = args
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            val body = """<SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"
                xmlns:ns1="urn:workflow"><SOAP-ENV:Body><ns1:newWorkflowEditDataResponse><Status>SUCCESS</Status>
                </ns1:newWorkflowEditDataResponse></SOAP-ENV:Body></SOAP-ENV:Envelope>""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/xml")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val endpoint = URI("http://127.0.0.1:${server.address.port}/apigateway/se/ws/wf_ws.php")
        try {
            val restClient = when (mode) {
                // Controle: transporte de producao SEM a guarda, para provar que o vazamento e capturado.
                "raw" -> RestClient.builder().requestFactory(JdkClientHttpRequestFactory())
                    .defaultHeader(HttpHeaders.AUTHORIZATION, secret).build()
                "key" -> SoapConfig(SoftExpertEnvrioment("windson", "u", "p", secret)).configure(RestClient.builder()).build()
                "basic" -> SoapConfig(SoftExpertEnvrioment("windson", "probe-user", secret, "")).configure(RestClient.builder()).build()
                else -> error("modo invalido")
            }
            SoftExpertSoapClient(restClient, SoftExpertEndpoints(endpoint, endpoint))
                .newWorkflowEditData(NewWorkflowEditDataRequest("P", "T"))
            println("PROBE-SENT")
            server.stop(0)
            exitProcess(0)
        } catch (e: IllegalStateException) {
            println("PROBE-REFUSED ${e.message}")
            server.stop(0)
            exitProcess(2)
        }
    }
}
