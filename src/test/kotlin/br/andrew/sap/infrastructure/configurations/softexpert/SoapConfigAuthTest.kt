package br.andrew.sap.infrastructure.configurations.softexpert

import br.andrew.sap.services.softexpert.soap.NewDocument2Request
import br.andrew.sap.services.softexpert.soap.NewWorkflowEditDataRequest
import br.andrew.sap.services.softexpert.soap.SoftExpertEndpoints
import br.andrew.sap.services.softexpert.soap.SoftExpertFile
import br.andrew.sap.services.softexpert.soap.SoftExpertSoapClient
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriComponentsBuilder
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Prova, contra um servidor HTTP local (sem chamar o SE real) e com o request factory de producao
 * (HttpClient do JDK), quais headers `Authorization` o cliente SOAP envia em cada modo, nos dois
 * web services (workflow `wf_ws.php` e documento `dc_ws.php`).
 */
class SoapConfigAuthTest {

    private class Captured(val path: String, val soapAction: String?, val authorization: List<String>)

    private lateinit var server: HttpServer
    private val requests = CopyOnWriteArrayList<Captured>()

    private val fakeKey = "fake.api-key.jwt-for-tests-only"
    private val user = "se-user"
    private val password = "se-pass-for-tests"
    private val basic = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            // Headers normaliza o nome; a lista contem TODAS as ocorrencias do header.
            val soapAction = exchange.requestHeaders.getFirst("SOAPAction")
            requests += Captured(
                exchange.requestURI.path,
                soapAction,
                exchange.requestHeaders["Authorization"]?.toList() ?: emptyList()
            )
            exchange.requestBody.readAllBytes()
            // SOAPAction = "urn:xxx#operacao" -> resposta SUCCESS da operacao.
            val (namespace, operation) = soapAction!!.trim('"').split('#')
            val body = """<?xml version="1.0" encoding="UTF-8"?>
                <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/" xmlns:ns1="$namespace">
                <SOAP-ENV:Body><ns1:${operation}Response><Status>SUCCESS</Status><Code>1</Code><Detail>ok</Detail>
                <RecordKey>9</RecordKey><RecordID>ID-1</RecordID></ns1:${operation}Response></SOAP-ENV:Body>
                </SOAP-ENV:Envelope>""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/xml; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun stopServer() = server.stop(0)

    private fun config(authorization: String, host: String = "windson") =
        SoapConfig(SoftExpertEnvrioment(host, user, password, authorization))

    /** Endereco resolvido por getUrl apontado para o servidor local, preservando o path. */
    private fun local(uri: URI): URI =
        UriComponentsBuilder.fromUri(uri).scheme("http").host("127.0.0.1").port(server.address.port)
            .build(true).toUri()

    /** Chama uma operacao de cada web service com o RestClient configurado por SoapConfig. */
    private fun callBoth(config: SoapConfig) {
        val client = SoftExpertSoapClient(
            config.configure(RestClient.builder()).build(),
            SoftExpertEndpoints(
                workflow = local(config.getUrl(SoapConfig.WORKFLOW_ADDRESS)),
                document = local(config.getUrl(SoapConfig.DOCUMENT_ADDRESS)),
            )
        )
        assertEquals("SUCCESS", client.newWorkflowEditData(NewWorkflowEditDataRequest("P", "T")).status)
        assertEquals("SUCCESS", client.newDocument2(NewDocument2Request("C", "T", "", "2026-12-09",
            listOf(SoftExpertFile("a.pdf", "x".toByteArray())))).status)
        assertEquals(
            listOf("/apigateway/se/ws/wf_ws.php", "/apigateway/se/ws/dc_ws.php"),
            requests.map { it.path }
        )
        assertEquals(
            listOf("\"urn:workflow#newWorkflowEditData\"", "\"urn:document#newDocument2\""),
            requests.map { it.soapAction }
        )
    }

    @Test
    fun `com API key envia um unico Authorization cru e nenhum Basic, em workflow e documento`() {
        callBoth(config(fakeKey))
        requests.forEach { assertEquals(listOf(fakeKey), it.authorization, "path ${it.path}") }
    }

    @Test
    fun `API key com espacos ou quebra de linha nas pontas e enviada aparada`() {
        callBoth(config("  $fakeKey\n"))
        requests.forEach { assertEquals(listOf(fakeKey), it.authorization, "path ${it.path}") }
    }

    @Test
    fun `sem API key mantem o HTTP Basic de user e password`() {
        callBoth(config(""))
        requests.forEach { assertEquals(listOf(basic), it.authorization, "path ${it.path}") }
    }

    @Test
    fun `API key so com espacos equivale a ausente (Basic)`() {
        callBoth(config("   "))
        requests.forEach { assertEquals(listOf(basic), it.authorization, "path ${it.path}") }
    }

    @Test
    fun `API key com quebra de linha interna e rejeitada sem expor o valor`() {
        listOf("abc\r\nX-Injected: 1", "abc\nX-Injected: 1").forEach {
            val ex = assertThrows<IllegalArgumentException> { config(it) }
            assertFalse(ex.message!!.contains("abc"))
            assertFalse(ex.message!!.contains("X-Injected"))
        }
    }

    @Test
    fun `loga o modo ativo e nunca a chave ou a senha, mesmo com TRACE ligado`() {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val previous = root.level
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        root.addAppender(appender)
        root.level = Level.TRACE
        try {
            callBoth(config(fakeKey))
            requests.clear()
            callBoth(config(""))
        } finally {
            root.level = previous
            root.detachAppender(appender)
        }
        val logs = appender.list.map { it.formattedMessage + " " + it.argumentArray?.joinToString() }
        assertTrue(logs.any { it.contains("autenticacao por API key") })
        assertTrue(logs.any { it.contains("autenticacao HTTP Basic") })
        logs.forEach {
            assertFalse(it.contains(fakeKey), "API key no log: evento com ${it.length} caracteres")
            assertFalse(it.contains(basic.removePrefix("Basic ")), "Basic no log")
            assertFalse(it.contains(password), "senha no log")
        }
        assertFalse(SoftExpertEnvrioment("windson", "u", "p", fakeKey).toString().contains(fakeKey))
    }

    @Test
    fun `beans de producao mantem o path apigateway com e sem reescrita de host`() {
        val semReescrita = config(fakeKey)
        assertEquals(URI("https://se.gruporovema.com.br/apigateway/se/ws/wf_ws.php"),
            semReescrita.getUrl(SoapConfig.WORKFLOW_ADDRESS))
        assertEquals(URI("https://se.gruporovema.com.br/apigateway/se/ws/dc_ws.php"),
            semReescrita.getUrl(SoapConfig.DOCUMENT_ADDRESS))
        val comReescrita = config(fakeKey, host = "se-hml.example.com")
        assertEquals(URI("https://se-hml.example.com/apigateway/se/ws/wf_ws.php"),
            comReescrita.getUrl(SoapConfig.WORKFLOW_ADDRESS))
        assertEquals(URI("https://se-hml.example.com/apigateway/se/ws/dc_ws.php"),
            comReescrita.getUrl(SoapConfig.DOCUMENT_ADDRESS))
        comReescrita.softExpertSoapClient(RestClient.builder())
    }

    @Test
    fun `host SaaS como host puro ou URL gera URLs https com path apigateway`() {
        listOf(
            "rovema.softexpert.app",
            "https://rovema.softexpert.app",
            "https://rovema.softexpert.app/",
            " https://rovema.softexpert.app ",
            "http://rovema.softexpert.app/qualquer/path",
        ).forEach { host ->
            val config = config(fakeKey, host)
            assertEquals(URI("https://rovema.softexpert.app/apigateway/se/ws/wf_ws.php"),
                config.getUrl(SoapConfig.WORKFLOW_ADDRESS), "soft.expert.host=$host")
            assertEquals(URI("https://rovema.softexpert.app/apigateway/se/ws/dc_ws.php"),
                config.getUrl(SoapConfig.DOCUMENT_ADDRESS), "soft.expert.host=$host")
        }
    }

    @Test
    fun `host como URL com porta explicita mantem a porta e o path`() {
        assertEquals(URI("https://se-hml.example.com:8443/apigateway/se/ws/wf_ws.php"),
            config("", "https://se-hml.example.com:8443").getUrl(SoapConfig.WORKFLOW_ADDRESS))
    }

    @Test
    fun `host como URL sem host e rejeitado sem ecoar o valor`() {
        val ex = assertThrows<IllegalArgumentException> {
            config("", "https:///sem-host").getUrl(SoapConfig.WORKFLOW_ADDRESS)
        }
        assertFalse(ex.message!!.contains("sem-host"))
    }
}
