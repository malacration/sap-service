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
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.RestTemplate
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Servidor de verdade: a N-esima chamada de cada caminho responde como [respostas] manda; "presa" so sai no fim do teste. */
class RepeticaoLeituraServiceLayerTest {
    private class Resposta(val status: Int = 200, val demora: Long = 0, val presa: Boolean = false, val corpoDepois: Long = 0,
                           val aguarda: CountDownLatch? = null)

    private val threads = Executors.newCachedThreadPool()
    private val fim = CountDownLatch(1)
    private val chamadas = ConcurrentHashMap<String, AtomicInteger>()
    private val respostas = ConcurrentHashMap<String, List<Resposta>>()
    private val servidor = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { troca ->
            val chave = "${troca.requestMethod} ${troca.requestURI.path.substringAfterLast('/')}"
            val vez = chamadas.computeIfAbsent(chave) { AtomicInteger() }.incrementAndGet()
            val r = respostas[chave]?.let { it.getOrElse(vez - 1) { _ -> it.last() } } ?: Resposta()
            if (r.presa) fim.await(10, TimeUnit.SECONDS)
            r.aguarda?.await(10, TimeUnit.SECONDS)
            Thread.sleep(r.demora)
            val corpo = "resposta $vez".toByteArray()
            runCatching {
                troca.responseHeaders.add("Content-Type", "text/plain")
                troca.sendResponseHeaders(r.status, corpo.size.toLong()); troca.responseBody.use { it.write(corpo, 0, 1); it.flush(); Thread.sleep(r.corpoDepois); it.write(corpo, 1, corpo.size - 1) }
            }
        }
        start()
    }
    private val url = "http://127.0.0.1:${servidor.address.port}"
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(RepeticaoLeituraServiceLayer::class.java) as Logger

    @BeforeEach fun escutar() { log.start(); logger.addAppender(log) }
    @AfterEach fun encerrar() { fim.countDown(); logger.detachAppender(log); servidor.stop(0); threads.shutdownNow() }

    private fun <T> comCliente(vararg propriedades: Pair<String, Any>, bloco: (RestTemplate) -> T): T =
        AnnotationConfigApplicationContext().use { contexto ->
            contexto.environment.propertySources.addFirst(MapPropertySource("teste",
                mapOf<String, Any>("sap.service.layer.url" to url, "sap.service.layer.repetir-leitura-ms" to "$ESPERA") + propriedades))
            contexto.register(SapEnvrioment::class.java, TemposServiceLayer::class.java, RepeticaoLeituraServiceLayer::class.java,
                PrazosServiceLayer::class.java, RestTemplateConfig::class.java, AuthService::class.java)
            contexto.refresh()
            bloco(contexto.getBean(RestTemplate::class.java))
        }

    private fun RestTemplate.ler(caminho: String) = getForObject("$url/b1s/v1/$caminho", String::class.java)
    private fun vezes(chave: String) = chamadas[chave]?.get() ?: 0
    private fun esperar(oQue: String, condicao: () -> Boolean) {
        val limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condicao()) { assertTrue(System.nanoTime() < limite, oQue); Thread.sleep(10) }
    }
    private fun registros() = log.list.toList().map { it.formattedMessage }

    @Test fun `leitura presa volta pela repeticao e a original e cancelada`() = comCliente("sap.service.layer.conexoes" to "3") { rest ->
        respostas["GET Presa"] = listOf(Resposta(presa = true), Resposta())
        val inicio = System.nanoTime()
        // mais vezes que conexoes: se a original ficasse presa no pool, as ultimas nao teriam conexao para repetir
        repeat(4) { chamadas.clear(); assertEquals("resposta 2", rest.ler("BusinessPartners('C0001')/Presa?\$filter=segredo")) }
        assertTrue((System.nanoTime() - inicio) / 1_000_000 < 4_000)
        assertEquals(4, registros().count { "a repeticao respondeu primeiro" in it }, registros().toString())
        assertTrue(registros().all { "/b1s/v1/BusinessPartners(…)/Presa" in it && "segredo" !in it })
    }

    @Test fun `leitura normal nao e repetida`() = comCliente { rest ->
        assertEquals("resposta 1", rest.ler("Rapida")); Thread.sleep(ESPERA * 2)
        assertEquals(1, vezes("GET Rapida")); assertEquals(emptyList<String>(), registros())
    }

    @Test fun `se a original responde antes, vale ela`() = comCliente { rest ->
        respostas["GET Demorada"] = listOf(Resposta(demora = ESPERA * 2), Resposta(presa = true))
        assertEquals("resposta 1", rest.ler("Demorada")); assertEquals(2, vezes("GET Demorada"))
        // a repeticao presa foi cancelada: as conexoes seguem livres
        repeat(6) { assertEquals("resposta ${it + 1}", rest.ler("Rapida")) }
    }

    @Test fun `gravacao, login e outras integracoes nunca sao repetidos`() = comCliente { rest ->
        listOf("POST Grava", "PATCH Grava", "DELETE Grava", "POST Login", "GET Fora").forEach { respostas[it] = listOf(Resposta(demora = ESPERA * 2)) }
        val grava = "$url/b1s/v1/Grava"
        rest.postForObject(grava, "x", String::class.java); rest.patchForObject(grava, "x", String::class.java); rest.delete(grava)
        rest.postForObject("$url/b1s/v1/Login", "x", String::class.java); rest.getForObject("$url/outra/Fora", String::class.java)
        listOf("POST Grava", "PATCH Grava", "DELETE Grava", "POST Login", "GET Fora").forEach { assertEquals(1, vezes(it), it) }
    }

    @Test fun `erro na repeticao nao derruba a original e o erro da original sai como sempre`(): Unit = comCliente { rest ->
        respostas["GET RepeticaoFalha"] = listOf(Resposta(demora = ESPERA * 3), Resposta(status = 500))
        assertEquals("resposta 1", rest.ler("RepeticaoFalha"))
        respostas["GET Recusada"] = listOf(Resposta(status = 401))
        assertThrows(HttpClientErrorException.Unauthorized::class.java) { rest.ler("Recusada") }
        respostas["GET ErroLento"] = listOf(Resposta(status = 500, demora = ESPERA * 2), Resposta(presa = true))
        assertThrows(HttpServerErrorException::class.java) { rest.ler("ErroLento") }
        Unit
    }

    @Test fun `sem conexao livre de sobra nao repete`() = comCliente("sap.service.layer.conexoes" to "2") { rest ->
        // folga larga: com a maquina carregada a original respondia antes de a repeticao tentar, e nao havia motivo a registrar
        respostas["GET Demorada"] = listOf(Resposta(demora = ESPERA * 10))
        assertEquals("resposta 1", rest.ler("Demorada"))
        assertEquals(1, vezes("GET Demorada")); esperar("faltou o motivo") { registros().size == 1 }
        assertTrue("sem conexao livre de sobra" in registros().single())
    }

    @Test fun `as repeticoes simultaneas tem limite`() = comCliente("sap.service.layer.conexoes" to "20", "sap.service.layer.repeticoes-simultaneas" to "1") { rest ->
        respostas["GET A"] = listOf(Resposta(demora = ESPERA * 6), Resposta(demora = ESPERA * 6))
        respostas["GET B"] = listOf(Resposta(demora = ESPERA * 2))
        val a = CompletableFuture.supplyAsync({ rest.ler("A") }, threads)
        esperar("A nao repetiu") { vezes("GET A") == 2 }
        assertEquals("resposta 1", rest.ler("B"))
        assertEquals(1, vezes("GET B")); a.get(5, TimeUnit.SECONDS)
        esperar("faltou o motivo") { registros().any { "/B" in it && "ja ha outras repeticoes" in it } }
    }

    @Test fun `sem configurar, ate quatro leituras presas sao repetidas ao mesmo tempo`() = comCliente("sap.service.layer.conexoes" to "20", "sap.service.layer.limite-repeticao-ms" to "0") { rest ->
        val nomes = (1..5).map { "L$it" }
        nomes.forEach { respostas["GET $it"] = listOf(Resposta(demora = ESPERA * 8)) }
        val leituras = nomes.map { CompletableFuture.supplyAsync({ rest.ler(it) }, threads) }
        esperar("nao repetiu quatro") { nomes.sumOf { vezes("GET $it") } == 9 }
        Thread.sleep(ESPERA * 2)
        assertEquals(listOf(1, 2, 2, 2, 2), nomes.map { vezes("GET $it") }.sorted())
        leituras.forEach { it.get(5, TimeUnit.SECONDS) }
    }

    @Test fun `repeticao presa e cancelada no limite e a segunda responde`() = comCliente("sap.service.layer.conexoes" to "5", "sap.service.layer.limite-repeticao-ms" to "$ESPERA") { rest ->
        respostas["GET Presa"] = listOf(Resposta(presa = true), Resposta(presa = true), Resposta())
        assertEquals("resposta 3", rest.ler("Presa"))
        assertTrue(registros().any { "repeticao cancelada sem resposta" in it && "(vez 1)" in it }, registros().toString())
        esperar("faltou a segunda") { registros().any { "a repeticao respondeu primeiro" in it && "(vez 2)" in it } }
        // original e primeira repeticao canceladas: as cinco conexoes seguem livres
        repeat(6) { assertEquals("resposta ${it + 1}", rest.ler("Rapida")) }
    }

    @Test fun `sem configurar, no maximo duas repeticoes, e a original continua valendo`() = comCliente("sap.service.layer.limite-repeticao-ms" to "$ESPERA") { rest ->
        respostas["GET Lenta"] = listOf(Resposta(demora = ESPERA * 7), Resposta(presa = true))
        assertEquals("resposta 1", rest.ler("Lenta"))
        assertEquals(3, vezes("GET Lenta"))
    }

    @Test fun `o numero de repeticoes por leitura e configuravel`() = comCliente("sap.service.layer.limite-repeticao-ms" to "$ESPERA",
        "sap.service.layer.repeticoes-por-leitura" to "5") { rest ->
        respostas["GET Presa"] = List(5) { Resposta(presa = true) } + Resposta()
        assertEquals("resposta 6", rest.ler("Presa"))
        esperar("faltou a quinta") { registros().any { "a repeticao respondeu primeiro" in it && "(vez 5)" in it } }
    }

    @Test fun `leitura sem vaga recebe a que uma repeticao presa devolve`() = comCliente("sap.service.layer.conexoes" to "20",
        "sap.service.layer.repeticoes-simultaneas" to "1", "sap.service.layer.limite-repeticao-ms" to "${ESPERA * 5}") { rest ->
        val responderA = CountDownLatch(1)
        val responderB = CountDownLatch(1)
        respostas["GET A"] = listOf(Resposta(aguarda = responderA), Resposta(presa = true))
        respostas["GET B"] = listOf(Resposta(presa = true), Resposta(aguarda = responderB))
        val a = CompletableFuture.supplyAsync({ rest.ler("A") }, threads)
        esperar("A nao repetiu") { vezes("GET A") == 2 }
        val b = CompletableFuture.supplyAsync({ rest.ler("B") }, threads)
        esperar("B nao recebeu a vaga") { vezes("GET B") == 2 }
        // A original so responde depois de B ocupar a vaga e antes de B libera-la.
        responderA.countDown()
        assertEquals("resposta 1", a.get(5, TimeUnit.SECONDS))
        responderB.countDown()
        assertEquals("resposta 2", b.get(5, TimeUnit.SECONDS))
        assertEquals(2, vezes("GET A"), "a vaga devolvida e de quem ja esperava")
    }

    @Test fun `sem conexao livre espera uma abrir para repetir`() = comCliente("sap.service.layer.conexoes" to "3") { rest ->
        respostas["POST Ocupa"] = listOf(Resposta(demora = ESPERA * 4))
        respostas["GET Presa"] = listOf(Resposta(presa = true), Resposta())
        val ocupa = CompletableFuture.supplyAsync({ rest.postForObject("$url/b1s/v1/Ocupa", "x", String::class.java) }, threads)
        esperar("a gravacao nao comecou") { vezes("POST Ocupa") == 1 }
        val leitura = CompletableFuture.supplyAsync({ rest.ler("Presa") }, threads)
        Thread.sleep(ESPERA * 2)
        assertEquals(1, vezes("GET Presa"))
        assertEquals("resposta 2", leitura.get(5, TimeUnit.SECONDS)); ocupa.get(5, TimeUnit.SECONDS)
        assertEquals(1, vezes("POST Ocupa"))
    }

    @Test fun `o limite nao corta a resposta que ja comecou a chegar`() = comCliente("sap.service.layer.limite-repeticao-ms" to "$ESPERA") { rest ->
        respostas["GET Presa"] = listOf(Resposta(presa = true), Resposta(corpoDepois = ESPERA * 2))
        assertEquals("resposta 2", rest.ler("Presa")); assertEquals(2, vezes("GET Presa"))
    }

    @Test fun `desligada nao repete nem entra no cliente`() = comCliente("sap.service.layer.repetir-leitura-ms" to "0") { rest ->
        respostas["GET Demorada"] = listOf(Resposta(demora = ESPERA * 2))
        assertEquals("resposta 1", rest.ler("Demorada")); assertEquals(1, vezes("GET Demorada"))
        assertEquals(3, rest.interceptors.size, "so o prazo, o diagnostico e o log de falhas")
    }

    @Test fun `com o diagnostico ligado cada tentativa aparece na sua linha`() {
        val tempos = LoggerFactory.getLogger(TemposServiceLayer::class.java) as Logger
        tempos.addAppender(log)
        try {
            comCliente("sap.service.layer.tempo-minimo-ms" to "0") { rest ->
                respostas["GET Presa"] = listOf(Resposta(presa = true), Resposta())
                rest.ler("Presa")
                esperar("faltou linha") { registros().count { "espera por conexao" in it } == 2 }
            }
            assertEquals(1, registros().count { "/Presa 200" in it }, registros().toString())
        } finally { tempos.detachAppender(log) }
    }

    private companion object { const val ESPERA = 200L }
}
