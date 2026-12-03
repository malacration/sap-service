package br.andrew.sap.infrastructure.configurations.softexpert

import br.andrew.sap.document.DeleteDocumentRequestType
import br.andrew.sap.document.DocumentoLocator
import br.andrew.sap.workflow.GetWorkflowRequestType
import br.andrew.sap.workflow.WorkflowLocator
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.ContextInitializer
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
import org.springframework.web.util.UriComponentsBuilder
import java.net.InetSocketAddress
import java.net.URL
import java.util.Base64

/**
 * Com DEBUG ligado (global e em org.apache.axis), as requisicoes SOAP dos dois stubs nao podem
 * deixar a API key nem o Basic em nenhum log. O controle sem a protecao prova que o Axis de fato
 * loga o header e que a captura funciona.
 */
class AxisLogGuardTest {

    private val fakeKey = "fake.api-key.jwt-for-log-tests-only"
    private val basicB64 = Base64.getEncoder().encodeToString("se-user:se-pass-log-test".toByteArray())
    private val soapFault = """
        <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/">
          <soapenv:Body><soapenv:Fault><faultcode>soapenv:Server</faultcode>
          <faultstring>stub</faultstring></soapenv:Fault></soapenv:Body>
        </soapenv:Envelope>
    """.trimIndent().toByteArray()

    private lateinit var server: HttpServer
    private val context get() = LoggerFactory.getILoggerFactory() as LoggerContext
    private lateinit var appender: ListAppender<ILoggingEvent>
    private var rootLevel: Level? = null
    private var axisLevel: Level? = null

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "text/xml; charset=utf-8")
            exchange.sendResponseHeaders(500, soapFault.size.toLong())
            exchange.responseBody.use { it.write(soapFault) }
        }
        server.start()
        rootLevel = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).level
        axisLevel = context.getLogger(AxisLogGuard.AXIS_LOGGER).level
        attachAppender()
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).apply { detachAppender(appender); level = rootLevel }
        context.getLogger(AxisLogGuard.AXIS_LOGGER).level = axisLevel
        AxisLogGuard.install()
    }

    private fun attachAppender() {
        appender = ListAppender<ILoggingEvent>().also { it.context = context; it.start() }
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(appender)
    }

    /** Simula o operador ligando DEBUG global e no pacote do Axis. */
    private fun enableDebug() {
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).level = Level.DEBUG
        context.getLogger(AxisLogGuard.AXIS_LOGGER).level = Level.DEBUG
    }

    private fun local(wsdlAddress: String) = URL(
        UriComponentsBuilder.fromHttpUrl(wsdlAddress)
            .scheme("http").host("127.0.0.1").port(server.address.port).toUriString()
    )

    private fun callBoth(config: SoapConfig) {
        val workflow = config.workflowStub(local(WorkflowLocator().workflowPortAddress))
        val document = config.documentStub(local(DocumentoLocator().documentoPortAddress))
        assertThrows<Exception> { workflow.getWorkflow(GetWorkflowRequestType().also { it.workflowID = "X" }) }
        assertThrows<Exception> {
            document.deleteDocument(DeleteDocumentRequestType().also {
                it.idcategory = "C"; it.iddocument = "D"; it.iduser = "U"; it.justify = "J"
            })
        }
    }

    private fun logged(): String = appender.list.joinToString("\n") {
        it.formattedMessage + " " + (it.throwableProxy?.message ?: "")
    }

    private fun keyConfig() = SoapConfig(SoftExpertEnvrioment("windson", "se-user", "se-pass-log-test", fakeKey))
    private fun basicConfig() = SoapConfig(SoftExpertEnvrioment("windson", "se-user", "se-pass-log-test", ""))

    private fun assertNoSecretsLogged() {
        val text = logged()
        assertFalse(text.contains(fakeKey), "API key apareceu no log")
        assertFalse(text.contains(basicB64), "Basic apareceu no log")
        assertFalse(text.contains("se-pass-log-test"), "senha apareceu no log")
        assertEquals(
            emptyList<String>(),
            appender.list.filter { AxisLogGuard.isAxisLogger(it.loggerName) && !it.level.isGreaterOrEqual(Level.INFO) }
                .map { it.loggerName }
        )
    }

    @Test
    fun `controle - sem a protecao o Axis loga a API key em DEBUG`() {
        val config = keyConfig()
        AxisLogGuard.uninstallForTests()
        enableDebug()
        callBoth(config)
        val text = logged()
        assertTrue(text.contains(fakeKey), "o vetor de vazamento (HTTPSender em DEBUG) deveria existir sem a protecao")
        assertTrue(appender.list.any { it.loggerName == "org.apache.axis.transport.http.HTTPSender" && it.formattedMessage.contains(fakeKey) })
    }

    @Test
    fun `com DEBUG ligado a API key nao aparece em log nos dois stubs`() {
        val config = keyConfig()
        enableDebug()
        callBoth(config)
        assertNoSecretsLogged()
    }

    @Test
    fun `com DEBUG ligado o Basic nao aparece em log nos dois stubs`() {
        val config = basicConfig()
        enableDebug()
        callBoth(config)
        assertNoSecretsLogged()
    }

    @Test
    fun `install eleva org apache axis para INFO e desliga o debug do HTTPSender`() {
        context.getLogger(AxisLogGuard.AXIS_LOGGER).level = Level.TRACE
        AxisLogGuard.install()
        assertEquals(Level.INFO, context.getLogger(AxisLogGuard.AXIS_LOGGER).level)
        context.getLogger(AxisLogGuard.AXIS_LOGGER).level = Level.DEBUG
        assertFalse(
            org.apache.commons.logging.LogFactory.getLog("org.apache.axis.transport.http.HTTPSender").isDebugEnabled
        )
    }

    @Test
    fun `protecao sobrevive a reset e reconfiguracao do logback`() {
        val config = keyConfig()
        try {
            context.reset()
            ContextInitializer(context).autoConfig()
            attachAppender()
            enableDebug()
            callBoth(config)
            assertNoSecretsLogged()
        } finally {
            context.reset()
            ContextInitializer(context).autoConfig()
        }
    }
}
