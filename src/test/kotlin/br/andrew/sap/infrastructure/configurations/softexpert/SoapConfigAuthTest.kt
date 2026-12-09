package br.andrew.sap.infrastructure.configurations.softexpert

import br.andrew.sap.document.DeleteDocumentRequestType
import br.andrew.sap.document.DocumentoLocator
import br.andrew.sap.workflow.GetWorkflowRequestType
import br.andrew.sap.workflow.WorkflowLocator
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.web.util.UriComponentsBuilder
import java.net.InetSocketAddress
import java.net.URL
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Prova, contra um servidor HTTP local (sem chamar o SE real), quais headers `Authorization` os
 * stubs Axis 1.4 enviam em cada modo de autenticacao.
 */
@ExtendWith(OutputCaptureExtension::class)
class SoapConfigAuthTest {

    private class Captured(val path: String, val authorization: List<String>)

    private lateinit var server: HttpServer
    private val requests = CopyOnWriteArrayList<Captured>()

    private val fakeKey = "fake.api-key.jwt-for-tests-only"
    private val soapFault = """
        <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/">
          <soapenv:Body><soapenv:Fault><faultcode>soapenv:Server</faultcode>
          <faultstring>stub</faultstring></soapenv:Fault></soapenv:Body>
        </soapenv:Envelope>
    """.trimIndent().toByteArray()

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            // Headers normaliza o nome; a lista contem TODAS as ocorrencias do header.
            requests += Captured(
                exchange.requestURI.path,
                exchange.requestHeaders["Authorization"]?.toList() ?: emptyList()
            )
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "text/xml; charset=utf-8")
            exchange.sendResponseHeaders(500, soapFault.size.toLong())
            exchange.responseBody.use { it.write(soapFault) }
        }
        server.start()
    }

    @AfterEach
    fun stopServer() = server.stop(0)

    /** Endereco do WSDL apontado para o servidor local, preservando o path /apigateway/... */
    private fun local(wsdlAddress: String): URL = URL(
        UriComponentsBuilder.fromHttpUrl(wsdlAddress)
            .scheme("http").host("127.0.0.1").port(server.address.port)
            .toUriString()
    )

    private fun config(authorization: String) =
        SoapConfig(SoftExpertEnvrioment("windson", "se-user", "se-pass", authorization))

    private fun callBoth(config: SoapConfig) {
        val workflow = config.workflowStub(local(WorkflowLocator().workflowPortAddress))
        val document = config.documentStub(local(DocumentoLocator().documentoPortAddress))
        // O servidor responde SOAP Fault: so interessa a requisicao enviada.
        assertThrows<Exception> { workflow.getWorkflow(GetWorkflowRequestType().also { it.workflowID = "X" }) }
        assertThrows<Exception> {
            document.deleteDocument(DeleteDocumentRequestType().also {
                it.idcategory = "C"; it.iddocument = "D"; it.iduser = "U"; it.justify = "J"
            })
        }
        assertEquals(
            listOf("/apigateway/se/ws/wf_ws.php", "/apigateway/se/ws/dc_ws.php"),
            requests.map { it.path }
        )
    }

    @Test
    fun `com API key envia um unico Authorization cru e nenhum Basic, em workflow e documento`() {
        callBoth(config(fakeKey))
        requests.forEach {
            assertEquals(listOf(fakeKey), it.authorization, "path ${it.path}")
        }
    }

    @Test
    fun `API key com espacos ou quebra de linha nas pontas e enviada aparada`() {
        callBoth(config("  $fakeKey\n"))
        requests.forEach { assertEquals(listOf(fakeKey), it.authorization) }
    }

    @Test
    fun `sem API key mantem o HTTP Basic de user e password`() {
        val expected = "Basic " + Base64.getEncoder().encodeToString("se-user:se-pass".toByteArray())
        callBoth(config(""))
        requests.forEach { assertEquals(listOf(expected), it.authorization, "path ${it.path}") }
    }

    @Test
    fun `API key so com espacos equivale a ausente (Basic)`() {
        callBoth(config("   "))
        requests.forEach {
            assertEquals(1, it.authorization.size)
            assertTrue(it.authorization.single().startsWith("Basic "))
        }
    }

    @Test
    fun `API key com quebra de linha interna e rejeitada sem expor o valor`() {
        val ex = assertThrows<IllegalArgumentException> { config("abc\r\nX-Injected: 1") }
        assertFalse(ex.message!!.contains("abc"))
        assertFalse(ex.message!!.contains("X-Injected"))
    }

    @Test
    fun `loga o modo ativo e nunca o valor da chave`(output: CapturedOutput) {
        config(fakeKey)
        assertTrue(output.out.contains("autenticacao por API key"))
        config("")
        assertTrue(output.out.contains("autenticacao HTTP Basic"))
        assertFalse(output.toString().contains(fakeKey))
        assertFalse(SoftExpertEnvrioment("windson", "u", "p", fakeKey).toString().contains(fakeKey))
    }

    @Test
    fun `beans de producao mantem o path apigateway com e sem reescrita de host`() {
        val semReescrita = config(fakeKey)
        assertEquals(
            "https://se.gruporovema.com.br/apigateway/se/ws/wf_ws.php",
            semReescrita.getUrl(WorkflowLocator().workflowPortAddress).toString()
        )
        assertEquals(
            "https://se.gruporovema.com.br/apigateway/se/ws/dc_ws.php",
            semReescrita.getUrl(DocumentoLocator().documentoPortAddress).toString()
        )
        val comReescrita = SoapConfig(SoftExpertEnvrioment("se-hml.example.com", "u", "p", fakeKey))
        assertEquals(
            "https://se-hml.example.com/apigateway/se/ws/wf_ws.php",
            comReescrita.getUrl(WorkflowLocator().workflowPortAddress).toString()
        )
        assertEquals(
            "https://se-hml.example.com/apigateway/se/ws/dc_ws.php",
            comReescrita.getUrl(DocumentoLocator().documentoPortAddress).toString()
        )
        assertNotNull(comReescrita.workFlowBinding())
        assertNotNull(comReescrita.documentBinding())
    }

    @Test
    fun `host SaaS rovema softexpert app gera URLs https com path apigateway`() {
        listOf("rovema.softexpert.app", "https://rovema.softexpert.app", "https://rovema.softexpert.app/", " https://rovema.softexpert.app ").forEach { host ->
            val config = SoapConfig(SoftExpertEnvrioment(host, "u", "p", fakeKey))
            assertEquals(
                "https://rovema.softexpert.app/apigateway/se/ws/wf_ws.php",
                config.getUrl(WorkflowLocator().workflowPortAddress).toString(),
                "soft.expert.host=$host"
            )
            assertEquals(
                "https://rovema.softexpert.app/apigateway/se/ws/dc_ws.php",
                config.getUrl(DocumentoLocator().documentoPortAddress).toString(),
                "soft.expert.host=$host"
            )
        }
    }
}
