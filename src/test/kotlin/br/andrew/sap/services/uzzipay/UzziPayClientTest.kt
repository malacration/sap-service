package br.andrew.sap.services.uzzipay

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.mock.http.client.MockClientHttpResponse
import org.springframework.web.client.RestTemplate
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class UzziPayClientTest {
    private val contexto = LoggerFactory.getILoggerFactory() as LoggerContext
    private val root = contexto.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    private val linhas = CopyOnWriteArrayList<String>()
    private val appender = object : AppenderBase<ILoggingEvent>() {
        override fun append(evento: ILoggingEvent) { linhas += evento.formattedMessage }
    }

    @BeforeEach
    fun capturarLog() {
        appender.context = contexto
        appender.start()
        root.addAppender(appender)
    }

    @AfterEach
    fun soltarLog() {
        root.detachAppender(appender)
        appender.stop()
    }

    @Test
    fun `recusa registra campo e codigo, e nunca o texto livre`() {
        val aviso = avisoDaRecusa("""{"message":"texto-livre","errors":[
            {"field":"payer.addresses[0].zipCode","code":"E001","description":"CEP 76800000 de Maria"},
            {"field":"payer.name","code":"Not valid: Maria","description":"texto-livre"}]}""")

        assertEquals("Falha na chamada à UzziPay (String): HTTP 400. " +
            "Recusado: field=payer.addresses[0].zipCode code=E001; field=payer.name", aviso)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "Bearer abc", "12345678901", "cliente@example.invalid", "https://pix.example.invalid", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0", "linha\\nnova",
        "3f2a9c7e1b", "a..b", "", "umNomeDeCampoGrandeDemaisParaSerUmIdentificador",
    ])
    fun `valor que nao e identificador fica fora do log`(valor: String) {
        assertEquals("Falha na chamada à UzziPay (String): HTTP 400", avisoDaRecusa("""{"errors":[{"field":"$valor","code":"$valor"}]}"""))
    }

    @Test
    fun `silencia so a thread da chamada, com duas em paralelo, e volta depois`() {
        val niveis = contexto.loggerList.associate { it.name to it.level }
        val log = LoggerFactory.getLogger("teste.outra.integracao") as Logger
        val dentro = CountDownLatch(2)
        val soltas = List(2) { CountDownLatch(1) }
        val chamadas = soltas.mapIndexed { n, solta ->
            thread {
                val rest = restQue {
                    log.error("DENTRO-$n")
                    dentro.countDown()
                    solta.await(20, TimeUnit.SECONDS)
                    throw SocketTimeoutException("SEGREDO")
                }
                runCatching { chamar(rest) }
                log.info("DEPOIS-$n")
            }
        }
        try {
            assertTrue(dentro.await(20, TimeUnit.SECONDS))
            log.info("OUTRA-THREAD")
            soltas[0].countDown()
            chamadas[0].join(20_000)
            assertTrue(linhas.containsAll(listOf("OUTRA-THREAD", "DEPOIS-0")), "$linhas")
            assertFalse("DEPOIS-1" in linhas)
        } finally {
            soltas.forEach { it.countDown() }
            chamadas.forEach { it.join(20_000) }
        }
        assertTrue("DEPOIS-1" in linhas)
        assertTrue(linhas.none { "DENTRO" in it || "SEGREDO" in it }, "$linhas")
        assertEquals(2, linhas.count { it == "Falha na chamada à UzziPay (String): SocketTimeoutException" })
        niveis.forEach { (nome, nivel) -> assertEquals(nivel, contexto.getLogger(nome).level, nome) }
    }

    @Test
    fun `silencio e reinstalado quando a configuracao do log e refeita`() {
        val filtros = contexto.turboFilterList.toList()
        val log = LoggerFactory.getLogger("teste.outra.integracao")
        try {
            contexto.turboFilterList.clear()
            assertThrows<UzziPayHttpException> { chamar(restQue { log.error("DENTRO"); throw SocketTimeoutException() }) }
            assertFalse("DENTRO" in linhas)
            assertEquals(1, contexto.turboFilterList.size)
        } finally {
            filtros.filterNot { it in contexto.turboFilterList }.forEach(contexto::addTurboFilter)
        }
    }

    private fun avisoDaRecusa(corpo: String): String {
        val rest = restQue {
            MockClientHttpResponse(corpo.toByteArray(), HttpStatus.BAD_REQUEST).also { it.headers.contentType = MediaType.APPLICATION_JSON }
        }
        assertThrows<UzziPayHttpException> { chamar(rest) }
        return linhas.single()
    }

    private fun restQue(responder: () -> MockClientHttpResponse) =
        RestTemplate().also { it.interceptors.add(ClientHttpRequestInterceptor { _, _, _ -> responder() }) }

    private fun chamar(rest: RestTemplate) =
        UzziPayClient.exchange(rest, String::class.java) { RequestEntity.get("https://pix.example.invalid").build() }
}
