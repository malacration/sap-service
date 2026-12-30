package br.andrew.sap.infrastructure.configurations

import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.BeansException
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestTemplate
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TemposServiceLayerTest {

    private val threads = Executors.newCachedThreadPool()
    private val chegou = CountDownLatch(1)
    private val servidor = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { troca ->
            val caminho = troca.requestURI.path
            if (caminho.endsWith("/Lenta")) { chegou.countDown(); Thread.sleep(DEMORA) }
            val corpo = (if (caminho.endsWith("/Login")) """{"SessionId":"s1","Version":"1","SessionTimeout":30}""" else "{}").toByteArray()
            troca.responseHeaders.add("Content-Type", "application/json")
            troca.sendResponseHeaders(if (caminho.endsWith("/Nada")) 404 else 200, corpo.size + if (caminho.endsWith("/Corpo")) 1L else 0L)
            troca.responseBody.use {
                it.write(corpo); it.flush()
                if (caminho.endsWith("/Corpo")) { Thread.sleep(DEMORA); it.write(' '.code) }
            }
        }
        start()
    }
    private val url = "http://127.0.0.1:${servidor.address.port}"
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(TemposServiceLayer::class.java) as Logger

    @BeforeEach fun escutar() { log.start(); logger.addAppender(log) }

    @AfterEach fun encerrar() { logger.detachAppender(log); servidor.stop(0); threads.shutdownNow() }

    private fun <T> comCliente(vararg propriedades: Pair<String, Any>, bloco: (AnnotationConfigApplicationContext, RestTemplate) -> T): T =
        AnnotationConfigApplicationContext().use { contexto ->
            contexto.environment.propertySources.addFirst(MapPropertySource("teste", mapOf<String, Any>("sap.service.layer.url" to url, "sap.service.layer.repetir-leitura-ms" to "0") + propriedades))
            contexto.register(SapEnvrioment::class.java, TemposServiceLayer::class.java, RepeticaoLeituraServiceLayer::class.java, PrazosServiceLayer::class.java, RestTemplateConfig::class.java, AuthService::class.java)
            contexto.refresh()
            bloco(contexto, contexto.getBean(RestTemplate::class.java))
        }

    private fun linhas(quantas: Int): List<String> {
        val limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (log.list.toList().size < quantas && System.nanoTime() < limite) Thread.sleep(10)
        return log.list.toList().map { it.formattedMessage }.also { assertEquals(quantas, it.size, it.toString()) }
    }

    private fun String.ms(parte: String) = Regex("$parte (\\d+)").find(this)!!.groupValues[1].toLong()

    /** Uma chamada lenta ocupa uma conexao; a outra sai enquanto ela esta em curso. */
    private fun duasJuntas(rest: RestTemplate) {
        val lenta = CompletableFuture.supplyAsync({ rest.getForObject("$url/b1s/v1/Lenta", String::class.java) }, threads)
        assertTrue(chegou.await(5, TimeUnit.SECONDS))
        rest.getForObject("$url/b1s/v1/Rapida", String::class.java)
        lenta.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `desligado nao registra nada nem mede`() = comCliente("sap.service.layer.tempo-minimo-ms" to "-1") { contexto, rest ->
        rest.getForObject("$url/b1s/v1/Rapida", String::class.java)
        contexto.getBean(AuthService::class.java).keepAlive()
        linhas(0)
        assertEquals(2, rest.interceptors.size, "so o prazo e o log de falhas")
    }

    @Test
    fun `sem configurar registra so de um segundo para cima`() {
        comCliente { contexto, rest ->
            assertTrue(contexto.getBean(TemposServiceLayer::class.java).ligado)
            rest.getForObject("$url/b1s/v1/Lenta", String::class.java)
            linhas(0)
            contexto.getBean(TemposServiceLayer::class.java).sessao(0, TimeUnit.MILLISECONDS.toNanos(999))
            linhas(0)
            contexto.getBean(TemposServiceLayer::class.java).sessao(0, TimeUnit.MILLISECONDS.toNanos(1000))
            linhas(1)
        }
    }

    /** As consultas do painel (.tasks/grafana/service-layer-tempos.json) leem estas linhas: mudar o texto quebra o painel. */
    @Test
    fun `o texto das linhas e o que o painel do Grafana le`() = comCliente("sap.service.layer.tempo-minimo-ms" to "0") { contexto, rest ->
        rest.getForObject("$url/b1s/v1/BusinessPartners('C0001')?x=1", String::class.java)
        contexto.getBean(TemposServiceLayer::class.java).sessao(0, TimeUnit.MILLISECONDS.toNanos(7))
        contexto.getBean(TemposServiceLayer::class.java).sessao(TimeUnit.MILLISECONDS.toNanos(5), null)
        val (chamada, login, espera) = linhas(3)
        assertTrue(Regex("Service Layer GET /b1s/v1/BusinessPartners\\(…\\) 200: total \\d+ ms = espera por conexao \\d+ \\+ abrir conexao \\d+ " +
            "\\(\\d+ novas\\) \\+ resposta \\d+ \\+ corpo \\d+; conexoes .+").matches(chamada), chamada)
        assertEquals("Service Layer sessao: espera pela trava 0 ms, login 7 ms", login)
        assertEquals("Service Layer sessao: espera pela trava 5 ms, login de outra thread", espera)
    }

    @Test
    fun `gravacao que nao volta avisa uma vez, e a leitura nao`() = comCliente { contexto, rest ->
        contexto.getBean(TemposServiceLayer::class.java).avisoGravacaoMs = DEMORA / 4
        rest.getForObject("$url/b1s/v1/Lenta", String::class.java)
        rest.postForObject("$url/b1s/v1/Rapida", "x", String::class.java)
        linhas(0)
        rest.postForObject("$url/b1s/v1/Orders(12)/Lenta", "x", String::class.java)
        assertEquals("Service Layer em curso: metodo POST caminho /b1s/v1/Orders(…)/Lenta sem resposta ha ${DEMORA / 4} ms", linhas(1).single())
    }

    @Test
    fun `separa a espera por conexao da resposta`() = comCliente("sap.service.layer.tempo-minimo-ms" to "0", "sap.service.layer.conexoes" to "1") { _, rest ->
        duasJuntas(rest)
        val linhas = linhas(2)
        val lenta = linhas.single { "/Lenta 200" in it }
        val rapida = linhas.single { "/Rapida 200" in it }
        assertTrue(lenta.ms("resposta") >= DEMORA - 50 && lenta.ms("espera por conexao") < 200 && "(1 novas)" in lenta, lenta)
        assertTrue(rapida.ms("espera por conexao") >= DEMORA / 2 && rapida.ms("resposta") < 200, rapida)
        assertTrue("pending: 1" in rapida && "max: 1" in rapida, rapida)
    }

    @Test
    fun `sem a propriedade o Service Layer usa 20 conexoes e a segunda chamada nao espera`() =
        comCliente("sap.service.layer.tempo-minimo-ms" to "0") { _, rest ->
            duasJuntas(rest)
            linhas(2).single { "/Rapida" in it }.let { assertTrue(it.ms("espera por conexao") < 200 && "max: 20" in it, it) }
        }

    @Test
    fun `corpo demorado aparece separado da resposta`() = comCliente("sap.service.layer.tempo-minimo-ms" to "0") { _, rest ->
        rest.getForObject("$url/b1s/v1/Corpo", String::class.java)
        linhas(1).single().let { assertTrue(it.ms("corpo") >= DEMORA - 50 && it.ms("resposta") < DEMORA / 2, it) }
    }

    @Test
    fun `registra so as chamadas acima do minimo`() = comCliente("sap.service.layer.tempo-minimo-ms" to "${DEMORA / 2}") { _, rest ->
        rest.getForObject("$url/b1s/v1/Rapida", String::class.java)
        rest.getForObject("$url/b1s/v1/Lenta", String::class.java)
        assertTrue("/Lenta" in linhas(1).single())
    }

    @Test
    fun `nao registra filtro da consulta nem o endereco de outras integracoes`() = comCliente("sap.service.layer.tempo-minimo-ms" to "0") { _, rest ->
        rest.getForObject("$url/bot-segredo/enviar", String::class.java)
        rest.getForObject("$url/b1s/v1/Rapida?filtro=segredo", String::class.java)
        assertTrue("segredo" !in linhas(1).single())
    }

    @Test
    fun `recusa e queda de conexao tambem sao registradas e chegam iguais a quem chamou`() {
        val fechada = ServerSocket(0).use { it.localPort }
        comCliente("sap.service.layer.tempo-minimo-ms" to "0") { _, rest ->
            assertThrows(HttpClientErrorException.NotFound::class.java) { rest.getForObject("$url/b1s/v1/Nada", String::class.java) }
            assertThrows(ResourceAccessException::class.java) { rest.getForObject("http://127.0.0.1:$fechada/b1s/v1/Fora", String::class.java) }
        }
        val linhas = linhas(2)
        assertTrue("/Nada 404" in linhas[0], linhas[0])
        assertTrue(Regex("/Fora \\w*Exception").containsMatchIn(linhas[1]), linhas[1])
    }

    @Test
    fun `login aparece com o tempo da trava e sem repetir enquanto a sessao vale`() = comCliente("sap.service.layer.tempo-minimo-ms" to "0") { contexto, _ ->
        val auth = contexto.getBean(AuthService::class.java)
        auth.keepAlive(); auth.keepAlive()
        val linhas = linhas(2)
        assertTrue("POST /b1s/v1/Login 200" in linhas[0], linhas[0])
        assertTrue(Regex("sessao: espera pela trava \\d+ ms, login \\d+ ms").containsMatchIn(linhas[1]), linhas[1])
    }

    @Test
    fun `endereco invalido do Service Layer nao impede a aplicacao de subir`() {
        listOf("https://localhost:500000", "sem-servidor", "").forEach { invalido ->
            comCliente("sap.service.layer.url" to invalido) { _, rest -> rest.getForObject("$url/b1s/v1/Rapida", String::class.java) }
        }
    }

    @Test
    fun `menos de uma conexao com o Service Layer impede a aplicacao de subir e diz qual propriedade corrigir`() {
        listOf("0", "-1").forEach { invalido ->
            val erro = assertThrows(BeansException::class.java) { comCliente("sap.service.layer.conexoes" to invalido) { _, _ -> } }
            val causas = generateSequence<Throwable>(erro) { it.cause }.mapNotNull { it.message }.toList()
            assertTrue(causas.any { it == "sap.service.layer.conexoes deve ser 1 ou mais (recebido: $invalido)" }, causas.toString())
        }
    }

    private companion object { const val DEMORA = 600L }
}
