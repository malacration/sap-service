package br.andrew.sap.infrastructure.configurations

import br.andrew.sap.infrastructure.configurations.PrazosServiceLayer.Classe
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.SessaoIndisponivelException
import br.andrew.sap.services.abstracts.nadaEnviado
import br.andrew.sap.services.abstracts.sapSemResposta
import br.andrew.sap.services.comercial.operacao.AndamentoOperacao
import br.andrew.sap.services.security.AuthService
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.beans.BeansException
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.http.HttpEntity
import org.springframework.http.HttpMethod
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestTemplate
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Servidor de verdade: "Presa" nunca responde; "Lenta" passa do limite de leitura; "Pinga" manda o corpo aos poucos; "Corta" para no meio. */
class PrazosServiceLayerTest {
    private val threads = Executors.newCachedThreadPool()
    private val fim = CountDownLatch(1)
    private val chamadas = ConcurrentHashMap<String, AtomicInteger>()
    @Volatile private var loginPreso = false
    /** Ha quantos segundos a sessao de 30 min foi aberta: renova a partir de 1680 e vence em 1770. */
    @Volatile private var idadeSessao = 0
    private val servidor = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { troca ->
            val nome = troca.requestURI.path.substringAfterLast('/')
            chamadas.computeIfAbsent("${troca.requestMethod} $nome") { AtomicInteger() }.incrementAndGet()
            if (nome.startsWith("Presa") || (nome == "Login" && loginPreso)) fim.await(20, TimeUnit.SECONDS)
            if (nome == "Lenta") Thread.sleep(LIMITE * 2)
            if (nome == "Fora") { troca.sendResponseHeaders(503, -1); troca.close(); return@createContext }
            val corpo = (if (nome == "Login") """{"SessionId":"s1","Version":"1","SessionTimeout":30,"Date":${System.currentTimeMillis() - idadeSessao * 1000L}}""" else "abcdef").toByteArray()
            runCatching {
                troca.responseHeaders.add("Content-Type", if (nome == "Login") "application/json" else "text/plain")
                troca.sendResponseHeaders(200, corpo.size.toLong())
                troca.responseBody.use { saida ->
                    if (nome == "Pinga") corpo.forEach { Thread.sleep(LIMITE / 2); saida.write(byteArrayOf(it)); saida.flush() }
                    else {
                        saida.write(corpo, 0, 1); saida.flush()
                        if (nome == "Corta") fim.await(20, TimeUnit.SECONDS)
                        saida.write(corpo, 1, corpo.size - 1)
                    }
                }
            }
        }
        start()
    }
    private val url = "http://127.0.0.1:${servidor.address.port}"
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(PrazosServiceLayer::class.java) as Logger

    @BeforeEach fun escutar() { log.start(); logger.addAppender(log) }
    @AfterEach fun encerrar() { fim.countDown(); logger.detachAppender(log); servidor.stop(0); threads.shutdownNow() }

    private fun <T> comCliente(vararg propriedades: Pair<String, Any>, bloco: (RestTemplate, AuthService) -> T): T =
        AnnotationConfigApplicationContext().use { contexto ->
            contexto.environment.propertySources.addFirst(MapPropertySource("teste", mapOf<String, Any>("sap.service.layer.url" to url,
                "sap.service.layer.repetir-leitura-ms" to "0") + listOf("conexao", "vaga", "login", "leitura").associate { "$PRAZO.$it-ms" to "$LIMITE" } + propriedades))
            contexto.register(SapEnvrioment::class.java, TemposServiceLayer::class.java, RepeticaoLeituraServiceLayer::class.java,
                PrazosServiceLayer::class.java, RestTemplateConfig::class.java, AuthService::class.java)
            contexto.refresh()
            bloco(contexto.getBean(RestTemplate::class.java), contexto.getBean(AuthService::class.java))
        }

    private fun RestTemplate.ler(caminho: String, base: String = url) = getForObject("$base/b1s/v1/$caminho", String::class.java)
    private fun vezes(chave: String) = chamadas[chave]?.get() ?: 0
    private fun cortes() = log.list.toList().onEach { assertEquals(Level.WARN, it.level) }.map { it.formattedMessage }
    private fun duracao(bloco: () -> Unit): Long { val inicio = System.nanoTime(); bloco(); return (System.nanoTime() - inicio) / 1_000_000 }
    private fun assertPerto(ms: Long, limite: Long = LIMITE) = assertTrue(ms in (limite - 50)..(limite + FOLGA), "$ms ms para um limite de $limite")

    @Test fun `cada chamada cai na sua classe, e a desconhecida conta como gravacao`() {
        fun classe(metodo: String, recurso: String) = PrazosServiceLayer.classe(metodo, "/b1s/v1/$recurso")
        assertEquals(Classe.LOGIN, classe("POST", "Login"))
        listOf("\$batch", "UserTablesMD", "UserFieldsMD(TableName='A',FieldID=1)", "UserObjectsMD('X')", "UserKeysMD").forEach { assertEquals(Classe.LOTE, classe("POST", it), it) }
        listOf("SQLQueries('a.sql')/List", "Attachments2(5)/\$value", "\$crossjoin(A,B)").forEach { assertEquals(Classe.LEITURA_LONGA, classe("GET", it), it) }
        listOf("Orders", "Orders(1)", "UserFieldsMD", "Login").forEach { assertEquals(Classe.LEITURA, classe("GET", it), it) }
        listOf("POST" to "Orders", "PATCH" to "Orders(1)", "DELETE" to "Orders(1)", "PUT" to "X('a')", "POST" to "SQLQueries", "POST" to "Attachments2",
            "POST" to "Orders(1)/Cancel", "QUERY" to "Novidade", "POST" to "Loginho").forEach { (m, r) -> assertEquals(Classe.GRAVACAO, classe(m, r), "$m $r") }
        assertEquals(Classe.GRAVACAO, PrazosServiceLayer.classe("POST", "/b1s/"))
    }

    @Test fun `leitura presa falha no limite, avisa no log sem o filtro e devolve a conexao`() = comCliente("sap.service.layer.conexoes" to "1") { rest, _ ->
        repeat(2) { assertPerto(duracao { assertTrue(sapSemResposta(assertThrows<ResourceAccessException> { rest.ler("BusinessPartners('C0001')/Presa?\$filter=segredo") })) }) }
        assertEquals("abcdef", rest.ler("Rapida"))
        assertEquals(2, vezes("GET Presa"), "a chamada cortada nao e reenviada")
        cortes().also { assertEquals(2, it.size) }.forEach {
            assertTrue(Regex("Service Layer cortada: classe leitura metodo GET caminho /b1s/v1/BusinessPartners\\(…\\)/Presa limite $LIMITE ms tempo \\d+ ms fase resposta").matches(it), it)
        }
    }

    @Test fun `com a repeticao ligada o total continua no limite da leitura`() =
        comCliente("sap.service.layer.repetir-leitura-ms" to "50", "sap.service.layer.limite-repeticao-ms" to "100") { rest, _ ->
            assertPerto(duracao { assertThrows<ResourceAccessException> { rest.ler("Presa") } })
            assertEquals(3, vezes("GET Presa"), "a original e as duas repeticoes de sempre")
            assertEquals(1, cortes().size, "so a original conta como corte")
        }

    @Test fun `consulta longa tem o limite dela`() = comCliente("$PRAZO.leitura-longa-ms" to "${LIMITE * 4}") { rest, _ ->
        assertEquals("abcdef", rest.ler("SQLQueries('a.sql')/Lenta"))
        assertEquals("abcdef", rest.ler("\$crossjoin(A,B)/Lenta?\$filter=x"), "a busca de cliente")
        assertPerto(duracao { assertThrows<ResourceAccessException> { rest.ler("SQLQueries('a.sql')/Presa") } }, LIMITE * 4)
        assertTrue("classe leitura-longa" in cortes().single() && "SQLQueries('a.sql')" in cortes().single(), cortes().toString())
    }

    @Test fun `gravacao e lote nao tem limite, nem numa conexao que ja serviu uma leitura`() = comCliente("sap.service.layer.conexoes" to "1") { rest, _ ->
        listOf("Lenta", "\$batch/Lenta").forEach { caminho ->
            assertEquals("abcdef", rest.ler("Rapida"))
            assertEquals("abcdef", rest.postForObject("$url/b1s/v1/$caminho", "x", String::class.java))
        }
        assertEquals(emptyList<String>(), cortes())
    }

    @Test fun `com limite configurado, a gravacao cortada sai como resultado incerto`() = comCliente("$PRAZO.gravacao-ms" to "$LIMITE") { rest, _ ->
        val erro = assertThrows<ResourceAccessException> { rest.postForObject("$url/b1s/v1/Orders/Presa", "x", String::class.java) }
        assertFalse(nadaEnviado(erro)); assertTrue(AndamentoOperacao.respostaPerdida(erro))
        assertTrue(cortes().single().endsWith("fase resposta (resultado incerto)"), cortes().toString())
        assertEquals(1, vezes("POST Presa"))
    }

    @Test fun `o limite conta o tempo sem receber nada, e o corpo que para no meio tambem e cortado`() = comCliente { rest, _ ->
        assertTrue(duracao { assertEquals("abcdef", rest.ler("Pinga")) } > LIMITE * 2)
        assertEquals(emptyList<String>(), cortes())
        assertTrue(sapSemResposta(assertThrows<Exception> { rest.ler("Corta") }))
        assertTrue(cortes().single().endsWith("fase corpo"), cortes().toString())
    }

    @Test fun `sem conexao livre a gravacao falha sem ter sido enviada`() = comCliente("sap.service.layer.conexoes" to "1") { rest, _ ->
        val ocupa = CompletableFuture.runAsync({ rest.postForObject("$url/b1s/v1/PresaOcupa", "x", String::class.java) }, threads)
        while (vezes("POST PresaOcupa") == 0) Thread.sleep(5)
        var erro: Exception? = null
        assertPerto(duracao { erro = assertThrows<ResourceAccessException> { rest.postForObject("$url/b1s/v1/Orders", "x", String::class.java) } })
        assertTrue(nadaEnviado(erro!!)); assertFalse(AndamentoOperacao.respostaPerdida(erro!!))
        assertTrue(cortes().single().endsWith("fase vaga (nada foi enviado)"), cortes().toString())
        assertEquals(0, vezes("POST Orders"))
        fim.countDown(); ocupa.get(5, TimeUnit.SECONDS)
    }

    @Test fun `SAP que aceita a conexao mas nao termina o https falha no limite de conexao`() {
        ServerSocket(0).use { mudo ->
            val seguro = "https://127.0.0.1:${mudo.localPort}"
            comCliente("sap.service.layer.url" to seguro) { rest, _ ->
                var erro: Exception? = null
                assertPerto(duracao { erro = assertThrows<ResourceAccessException> { rest.postForObject("$seguro/b1s/v1/Orders", "x", String::class.java) } })
                assertTrue(nadaEnviado(erro!!)); assertTrue(sapSemResposta(erro!!))
                assertTrue(cortes().single().endsWith("fase conexao (nada foi enviado)"), cortes().toString())
            }
        }
    }

    @Test fun `conexao recusada nao e corte, e a gravacao nao foi enviada`() {
        val fechada = ServerSocket(0).use { it.localPort }
        comCliente { rest, _ ->
            val erro = assertThrows<ResourceAccessException> { rest.postForObject("http://127.0.0.1:$fechada/b1s/v1/Orders", "x", String::class.java) }
            assertTrue(nadaEnviado(erro)); assertFalse(AndamentoOperacao.respostaPerdida(erro))
        }
        assertEquals(emptyList<String>(), cortes())
    }

    /** A biblioteca so reenvia se a pausa dela (1 s) couber no limite da resposta; com 0 ou menos que isso, estes testes passariam a toa. */
    private val comReenvio = listOf("leitura", "gravacao", "lote").map { "$PRAZO.$it-ms" to "3000" }.toTypedArray()

    @Test fun `gravacao que recebe 503 nao e reenviada, em nenhum servidor, e a leitura continua sendo`() = comCliente(*comReenvio) { rest, _ ->
        fun chamar(metodo: String, caminho: String) = assertThrows<HttpServerErrorException> {
            rest.exchange("$url/$caminho", HttpMethod.valueOf(metodo), HttpEntity("x"), String::class.java)
        }
        listOf("POST" to "b1s/v1/Orders/Fora", "PATCH" to "b1s/v1/Orders(1)/Fora", "PUT" to "b1s/v1/X/Fora", "DELETE" to "b1s/v1/X/Fora").forEach { (metodo, caminho) ->
            chamar(metodo, caminho)
            assertEquals(1, vezes("$metodo Fora"), metodo)
        }
        chamar("POST", "b1s/v1/\$batch/Fora"); chamar("POST", "uzzipay/Fora")
        assertEquals(3, vezes("POST Fora"))
        chamar("GET", "b1s/v1/Orders/Fora")
        assertEquals(2, vezes("GET Fora"))
    }

    @Test fun `503 seguido de queda e resultado incerto, com um unico envio`() {
        val recebidas = AtomicInteger()
        ServerSocket(0).use { sap ->
            CompletableFuture.runAsync({
                sap.accept().use { conexao ->
                    val entrada = conexao.getInputStream().bufferedReader()
                    if (entrada.readLine().startsWith("POST")) recebidas.incrementAndGet()
                    while (entrada.readLine().isNotEmpty()) Unit
                    sap.close()
                    conexao.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }, threads)
            comCliente(*comReenvio) { rest, _ ->
                val erro = assertThrows<HttpServerErrorException> { rest.postForObject("http://127.0.0.1:${sap.localPort}/b1s/v1/\$batch", "x", String::class.java) }
                assertFalse(nadaEnviado(erro)); assertTrue(AndamentoOperacao.respostaPerdida(erro))
                assertEquals(1, recebidas.get())
            }
        }
    }

    @Test fun `outras integracoes seguem sem limite`() = comCliente { rest, _ ->
        assertEquals("abcdef", rest.getForObject("$url/bankplus/Lenta", String::class.java))
        assertEquals("abcdef", rest.postForObject("$url/uzzipay/Lenta", "x", String::class.java))
        assertEquals(emptyList<String>(), cortes())
    }

    @Test fun `login preso - quem esperava recebe a mesma falha, e o seguinte tenta de novo`() = comCliente { _, auth ->
        loginPreso = true
        val largada = CountDownLatch(1)
        val esperas = (1..20).map { CompletableFuture.supplyAsync({ largada.await(); runCatching { auth.keepAlive() }.exceptionOrNull() }, threads) }
        val total = duracao { largada.countDown(); esperas.forEach { it.get(20, TimeUnit.SECONDS) } }
        val falhas = esperas.map { it.get()!! }
        assertPerto(total)
        assertEquals(1, vezes("POST Login"))
        falhas.forEach { assertSame(falhas.first(), it) }
        assertTrue(falhas.first() is SessaoIndisponivelException && nadaEnviado(falhas.first()) && sapSemResposta(falhas.first()))
        assertTrue("classe login" in cortes().single(), cortes().toString())

        loginPreso = false
        assertEquals("s1", auth.keepAlive().sessionId)
        assertEquals(2, vezes("POST Login"))
    }

    @Test fun `renovacao que falha antes do vencimento segue com a sessao atual, sem tentar de novo a cada chamada`() = comCliente { _, auth ->
        idadeSessao = 1_700
        val atual = auth.keepAlive()
        loginPreso = true
        assertPerto(duracao { assertSame(atual, auth.keepAlive()) })
        repeat(3) { assertSame(atual, auth.keepAlive()) }
        assertEquals(2, vezes("POST Login"))
        assertThrows<SessaoIndisponivelException> { auth.refreshToken() }
        assertEquals(3, vezes("POST Login"), "renovacao forcada = o SAP recusou a sessao: a atual nao serve")
    }

    @Test fun `renovacao que falha com a sessao vencida continua sendo falha`() = comCliente { _, auth ->
        idadeSessao = 1_780
        auth.keepAlive()
        loginPreso = true
        assertThrows<SessaoIndisponivelException> { auth.keepAlive() }
    }

    @Test fun `zero e sem limite tambem para a conexao e a vaga`() = comCliente("sap.service.layer.conexoes" to "1", "$PRAZO.vaga-ms" to "0",
        "$PRAZO.conexao-ms" to "0", "$PRAZO.leitura-ms" to "0") { rest, _ ->
        val outra = CompletableFuture.supplyAsync({ rest.ler("Lenta") }, threads)
        while (vezes("GET Lenta") == 0) Thread.sleep(5)
        assertEquals("abcdef", rest.ler("Rapida")); assertEquals("abcdef", outra.get(5, TimeUnit.SECONDS))
    }

    @Test fun `limite negativo impede a aplicacao de subir e diz qual propriedade corrigir`() {
        val erro = assertThrows<BeansException> { comCliente("$PRAZO.leitura-longa-ms" to "-1") { _, _ -> } }
        assertTrue(generateSequence<Throwable>(erro) { it.cause }.any { it.message == "$PRAZO.leitura-longa-ms deve ser 0 ou mais (recebido: -1)" })
    }

    private companion object {
        const val LIMITE = 400L
        const val FOLGA = 1_500L
        const val PRAZO = "sap.service.layer.prazo"
    }
}
