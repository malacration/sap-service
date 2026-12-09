package br.andrew.sap.infrastructure.configurations.softexpert

import br.andrew.sap.services.softexpert.soap.NewDocument2Request
import br.andrew.sap.services.softexpert.soap.NewWorkflowEditDataRequest
import br.andrew.sap.services.softexpert.soap.SoftExpertEndpoints
import br.andrew.sap.services.softexpert.soap.SoftExpertFile
import br.andrew.sap.services.softexpert.soap.SoftExpertSoapClient
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriComponentsBuilder
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpRequest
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

    /** Mensagem + stack trace completo (causas e suprimidas): o que um log de erro registraria. */
    private fun rendered(t: Throwable): String = StringWriter().also { t.printStackTrace(PrintWriter(it)) }.toString()

    private val keyStart = "FAKEKEYSTART"
    private val keyEnd = "FAKEKEYEND"
    private val invalidChars = listOf("\r\n", "\n", "\r", "\t", "\u0000", "\u0001", "\u001b", "\u007f", "\u00e9", "\u00a0", "\u2028")

    @Test
    fun `controle - o HttpClient do JDK ecoa o valor invalido inteiro na excecao`() {
        val ex = assertThrows<IllegalArgumentException> {
            HttpRequest.newBuilder(URI("http://127.0.0.1/")).header("Authorization", "$keyStart\u0001$keyEnd")
        }
        assertTrue(rendered(ex).contains(keyStart))
    }

    @Test
    fun `API key com qualquer caractere invalido para header e rejeitada na subida sem expor o valor`() {
        invalidChars.forEach { bad ->
            val ex = assertThrows<IllegalArgumentException>("char ${bad.map { it.code }}") {
                config("$keyStart${bad}X-Injected: 1$keyEnd")
            }
            val text = rendered(ex)
            assertFalse(text.contains(keyStart), "char ${bad.map { it.code }}")
            assertFalse(text.contains(keyEnd))
            assertFalse(text.contains("X-Injected"))
            assertTrue(ex.message!!.contains("caractere invalido"))
        }
    }

    @Test
    fun `API key com espaco interno e caracteres de JWT e aceita`() {
        callBoth(config("a.b-c_d~e+f/g=h i j"))
        requests.forEach { assertEquals(listOf("a.b-c_d~e+f/g=h i j"), it.authorization) }
    }

    private val contextRunner = ApplicationContextRunner()
        .withUserConfiguration(SoftExpertEnvrioment::class.java, SoapConfig::class.java)
        .withBean(RestClient.Builder::class.java, { RestClient.builder() })

    /** Sobe o contexto Spring, que falha; devolve tudo que um log da falha mostraria. */
    private fun failedStartup(vararg properties: String): String {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        var failure: Throwable? = null
        try {
            contextRunner.withPropertyValues(*properties).run { failure = it.startupFailure }
        } finally {
            root.detachAppender(appender)
        }
        assertNotNull(failure, "o contexto deveria falhar")
        val logs = appender.list.joinToString("\n") {
            it.formattedMessage + " " + (it.throwableProxy?.let { p -> ThrowableProxyUtil.asString(p) } ?: "")
        }
        return rendered(failure!!) + "\n" + logs
    }

    @Test
    fun `contexto Spring com API key invalida falha sem o valor na cadeia de causas nem no log`() {
        val text = failedStartup("softexpert.api.authorization=$keyStart\u0001$keyEnd")
        assertTrue(text.contains("caractere invalido"), text)
        assertFalse(text.contains(keyStart))
        assertFalse(text.contains(keyEnd))
    }

    @Test
    fun `contexto Spring com host URL malformada falha sem expor user e senha`() {
        listOf(
            "https://probe-user:FAKEHOSTPASS@se.example.com/invalid path",
            "https://probe-user:FAKEHOSTPASS@se_example",
            "probe-user:FAKEHOSTPASS@se.example.com",
        ).forEach { host ->
            val text = failedStartup("soft.expert.host=$host")
            assertTrue(text.contains("soft.expert.host invalido"), text)
            assertFalse(text.contains("FAKEHOSTPASS"), "host=$host")
            assertFalse(text.contains("probe-user"), "host=$host")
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
    fun `host URL malformada ou com caractere invalido e rejeitada sem ecoar o valor nem guardar a causa`() {
        listOf(
            "https:///FAKEHOSTPASS",
            "https://probe-user:FAKEHOSTPASS@se.example.com/invalid path",
            "https://probe-user:FAKEHOSTPASS@se_example",
            "https://[FAKEHOSTPASS",
            "probe-user:FAKEHOSTPASS@se.example.com",
            "FAKEHOSTPASS invalido",
        ).forEach { host ->
            val ex = assertThrows<IllegalArgumentException>("host=$host") {
                config("", host).getUrl(SoapConfig.WORKFLOW_ADDRESS)
            }
            assertNull(ex.cause, "host=$host")
            assertFalse(rendered(ex).contains("FAKEHOSTPASS"), "host=$host")
        }
    }

    @Test
    fun `host URL valida com user e senha usa so o host`() {
        assertEquals(URI("https://se.example.com/apigateway/se/ws/wf_ws.php"),
            config("", "https://probe-user:FAKEHOSTPASS@se.example.com").getUrl(SoapConfig.WORKFLOW_ADDRESS))
    }

    @Test
    fun `toString do ambiente nao mostra user e senha do host`() {
        listOf(
            "https://probe-user:FAKEHOSTPASS@se.example.com/x",
            "probe-user:FAKEHOSTPASS@se.example.com",
            " http://a:b@FAKEHOSTPASS@se.example.com",
        ).forEach { host ->
            val text = SoftExpertEnvrioment(host, "u", "p", "").toString()
            assertFalse(text.contains("FAKEHOSTPASS"), text)
            assertFalse(text.contains("probe-user"), text)
            assertTrue(text.contains("***@se.example.com"), text)
        }
        assertEquals("SoftExpertEnvrioment(host=se.example.com/a@b, authMode=basic)",
            SoftExpertEnvrioment("se.example.com/a@b", "u", "p", "").toString())
    }
}
