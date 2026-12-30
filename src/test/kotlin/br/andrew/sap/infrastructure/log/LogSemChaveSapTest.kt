package br.andrew.sap.infrastructure.log

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.status.Status
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.ResourceAccessException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.file.Path

/** Usa o logback-spring.xml de verdade, ao lado do padrao do Spring Boot, em contextos separados do log dos testes. */
class LogSemChaveSapTest {
    private val abertos = mutableListOf<LoggerContext>()
    @AfterEach fun fechar() = abertos.forEach { it.stop() }

    private fun contexto(xml: InputStream, vararg propriedades: Pair<String, String>) = LoggerContext().also { ctx ->
        abertos += ctx
        ctx.mdcAdapter = LogbackMDCAdapter() // no programa quem liga e o slf4j; sem ele nenhum evento e gravado
        propriedades.forEach { (chave, valor) -> ctx.putProperty(chave, valor) }
        xml.use { JoranConfigurator().apply { context = ctx }.doConfigure(it) }
        val problemas = ctx.statusManager.copyOfStatusList.filter { it.effectiveLevel >= Status.WARN }
        assertTrue(problemas.isEmpty(), problemas.toString())
    }
    private fun nosso(vararg propriedades: Pair<String, String>) = contexto(javaClass.getResourceAsStream("/logback-spring.xml")!!, *propriedades)
    private fun padrao(vararg propriedades: Pair<String, String>) = contexto("""<configuration packagingData="true">
        <include resource="org/springframework/boot/logging/logback/defaults.xml"/>
        <include resource="org/springframework/boot/logging/logback/console-appender.xml"/>
        <root level="INFO"><appender-ref ref="CONSOLE"/></root></configuration>""".byteInputStream(), *propriedades)

    private fun LoggerContext.appender(nome: String) = getLogger("ROOT").getAppender(nome) as OutputStreamAppender<ILoggingEvent>?
    private fun LoggerContext.linha(mensagem: String, erro: Throwable? = null, vararg args: Any): String {
        val evento = LoggingEvent("x", getLogger("br.andrew.sap.infrastructure.configurations.TemposServiceLayer"), Level.WARN, mensagem, erro, args)
        evento.setInstant(java.time.Instant.EPOCH)
        return String(appender("CONSOLE")!!.encoder.encode(evento))
    }

    @Test fun `o formato e o do Spring Boot, letra por letra`() {
        val (nosso, padrao) = nosso() to padrao()
        listOf(
            "Service Layer GET /b1s/v1/Orders(…) 200: total 1500 ms = espera por conexao 0 + abrir conexao 3 (1 novas) + resposta 1493 + corpo 4; " +
                "conexoes [leased: 1; pending: 0; available: 2; max: 20]",
            "Service Layer GET /b1s/v1/SQLQueries('produto-tabela-v3.sql')/List 200: total 2300 ms",
            "Service Layer cortada: classe gravacao metodo POST caminho /b1s/v1/Orders limite 15000 ms tempo 15002 ms fase vaga (nada foi enviado)",
            "Pedido (123) do cliente 'X' sem endereco",
        ).forEach { assertEquals(padrao.linha(it), nosso.linha(it)) }
        val erro = IllegalStateException("falhou (12)", RuntimeException("causa 'a'"))
        assertEquals(padrao.linha("Erro {}", erro, 5), nosso.linha("Erro {}", erro, 5))
        assertTrue("Caused by: java.lang.RuntimeException: causa 'a'" in nosso.linha("Erro", erro))
        assertTrue(Regex("\\tat org\\.junit\\S+ ~?\\[junit-").containsMatchIn(nosso.linha("Erro", erro)), "o jar de cada linha da pilha fica")
    }

    @Test fun `a chave some da mensagem e da pilha, inclusive nas causas e nas excecoes suprimidas`() {
        val url = "https://sap:50000/b1s/v1/BusinessPartners('CLI0001')"
        val recusa = HttpClientErrorException(HttpStatus.BAD_REQUEST, "400 Bad Request on GET request for \"$url/X\": [no body]")
        recusa.addSuppressed(ResourceAccessException("I/O error on GET request for \"$url\": Read timed out", SocketTimeoutException("Read timed out")))
        val erro = IllegalStateException("Nao foi possivel ler: ${recusa.message}", recusa)
        listOf(nosso(), nosso("LOG_EXCEPTION_CONVERSION_WORD" to "%wex")).forEach { log ->
            val linha = log.linha("Falhou: {}", erro, recusa.message!!)
            assertFalse("CLI0001" in linha, linha)
            // a mensagem, a excecao, a causa e a suprimida
            assertEquals(4, linha.split("https://sap:50000/b1s/v1/BusinessPartners(…)").size - 1, linha)
            assertTrue("BusinessPartners(…)/X\": [no body]" in linha && "\": Read timed out" in linha && "\tat " in linha, linha)
        }
    }

    @Test fun `arquivo de log so quando configurado, tambem sem a chave`(@TempDir pasta: Path) {
        assertNull(nosso().appender("FILE"))
        val arquivo = pasta.resolve("app.log")
        val log = nosso("LOG_FILE" to arquivo.toString())
        log.getLogger("teste").warn("GET /b1s/v1/BusinessPartners('CLI0001') falhou")
        log.stop()
        assertTrue(arquivo.toFile().readText().trimEnd().endsWith(" : GET /b1s/v1/BusinessPartners(…) falhou"), arquivo.toFile().readText())
    }
}
