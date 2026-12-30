package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.controllers.comercial.CorrecaoPendenciaController
import br.andrew.sap.controllers.comercial.PedidoLiberacaoContrato
import br.andrew.sap.controllers.comercial.VendaFuturaStatusHandler
import br.andrew.sap.controllers.handler.ControllerAdviceExceptionHandler
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
import br.andrew.sap.services.comercial.operacao.RedisOperacaoStore
import br.andrew.sap.services.comercial.operacao.ResultadoOperacao
import br.andrew.sap.services.comercial.operacao.SituacaoOperacao
import br.andrew.sap.services.comercial.operacao.Submissao
import br.andrew.sap.services.integracao.TelegramRequestService
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor

/** O proxy corta a resposta em ~1,6 s: a tela recebe uma mensagem antes disso e o trabalho continua. */
@Timeout(30)
class DecisaoContratoNoPrazoTest {
    private val decisoes = mock<DecisaoContratoService>()
    private val curto = Duration.ofMillis(50)
    private val longo = Duration.ofSeconds(20)
    private var momento = Instant.parse("2026-12-22T12:00:00Z")
    private val tela = DecisaoContratoNoPrazo(decisoes).also { it.agora = { momento } }
    private val admin = User("1", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(), listOf("admin"))
    private val sapLento = CountDownLatch(1)
    private fun linha(contrato: Int) = ContratoExcluidoPrevia(contrato, "motivo", emptyList(), null, emptyList(), false, emptyList(), 0)

    @AfterEach
    fun soltar() { sapLento.countDown(); SecurityContextHolder.clearContext() }

    private fun demorar(depois: () -> List<ContratoExcluidoPrevia> = { listOf(linha(717)) }) {
        whenever(decisoes.listar()).doAnswer { sapLento.await(); depois() }
        tela.prazo = curto
        assertEquals("EM_ANDAMENTO", assertThrows<ConsultaEmAndamentoException> { tela.listar() }.codigo)
    }

    @Test
    fun `o prazo cabe no corte do proxy`() = assertTrue(tela.prazo <= Duration.ofMillis(1300))

    @Test
    fun `no tempo normal cada consulta le o SAP de novo`() {
        tela.prazo = longo
        whenever(decisoes.listar()).doReturn(listOf(linha(717)))
        repeat(2) { assertEquals(listOf(717), tela.listar().map { it.contrato }) }
        verify(decisoes, times(2)).listar()
    }

    @Test
    fun `consultar de novo espera a mesma leitura e recebe o resultado uma vez`() {
        demorar()
        assertThrows<ConsultaEmAndamentoException> { tela.listar() }
        sapLento.countDown()
        tela.prazo = longo
        assertEquals(listOf(717), tela.listar().map { it.contrato })
        verify(decisoes, times(1)).listar()
        tela.listar()
        verify(decisoes, times(2)).listar()
    }

    @Test
    fun `leitura antiga nao e aproveitada`() {
        demorar()
        sapLento.countDown()
        tela.prazo = longo
        esperar { runCatching { verify(decisoes).listar() }.isSuccess }
        Thread.sleep(100)
        momento = momento.plusSeconds(60)
        tela.listar()
        verify(decisoes, times(2)).listar()
    }

    @Test
    fun `leitura presa e abandonada depois de dois minutos, e a consulta seguinte le de novo`() {
        demorar()
        momento = momento.plusSeconds(119)
        assertThrows<ConsultaEmAndamentoException> { tela.listar() }
        verify(decisoes, times(1)).listar()

        momento = momento.plusSeconds(1)
        tela.prazo = longo
        doReturn(listOf(linha(718))).whenever(decisoes).listar()
        assertEquals(listOf(718), tela.listar().map { it.contrato })
        verify(decisoes, times(2)).listar()
    }

    /** Sem isto, com o SAP lento e falhando, a tela so mostrava "esta demorando" e nada ia para o log. */
    @Test
    fun `falha depois do prazo vai para o log e para a consulta seguinte, uma vez`() {
        val logger = LoggerFactory.getLogger(DecisaoContratoNoPrazo::class.java) as Logger
        val log = ListAppender<ILoggingEvent>().also { it.start(); logger.addAppender(it) }
        try {
            demorar { throw IllegalStateException("odbc fora") }
            sapLento.countDown()
            esperar { log.list.isNotEmpty() }
            assertEquals("odbc fora", log.list.single().throwableProxy.message)
            tela.prazo = longo
            momento = momento.plusSeconds(60)
            assertEquals("odbc fora", assertThrows<IllegalStateException> { tela.listar() }.message)
            verify(decisoes, times(1)).listar()

            doReturn(listOf(linha(717))).whenever(decisoes).listar()
            assertEquals(listOf(717), tela.listar().map { it.contrato })

            // dentro do prazo a falha ja chega a quem consultou: nao repete no log daqui
            doThrow(IllegalStateException("odbc fora")).whenever(decisoes).listar()
            assertThrows<IllegalStateException> { tela.listar() }
            assertEquals(1, log.list.size)
        } finally { logger.detachAppender(log) }
    }

    @Test
    fun `correcao aplicada, mesmo com erro, descarta a leitura comecada antes`() {
        val service = mock<CorrecaoPendenciaService>()
        val operacoes = mock<ExecutorOperacoesVendaFutura>()
        val controller = CorrecaoPendenciaController(service, operacoes, tela)
        whenever(service.contrato("C3-60689")).doReturn(131)
        whenever(service.aplicar("C3-60689", admin)).doThrow(IllegalStateException("parou no meio"))
        whenever(operacoes.iniciarComResultado(any(), any(), any(), any(), any(), any())).doAnswer {
            assertThrows<IllegalStateException> { it.getArgument<() -> ResultadoOperacao>(5).invoke() }
            Submissao(OperacaoVendaFutura("x", "t", 131, SituacaoOperacao.ERRO, "Fulano", "parou"), true)
        }
        demorar()
        controller.aplicar("C3-60689", admin)
        tela.prazo = longo
        doReturn(listOf(linha(22))).whenever(decisoes).listar()
        assertEquals(listOf(22), tela.listar().map { it.contrato })
    }

    @Test
    fun `depois de uma decisao a lista e lida de novo`() {
        demorar()
        tela.prazo = longo
        whenever(decisoes.registrar(any(), any(), any(), any())).doReturn(linha(22))
        tela.registrar(22, "Devolver ao cliente", admin, emptyList())
        doReturn(listOf(linha(22))).whenever(decisoes).listar()
        assertEquals(listOf(22), tela.listar().map { it.contrato })
    }

    /** Em homologacao a gravacao levou cerca de 3 s, e a tela recebia "resultado incerto" de uma decisao que entrou. */
    @Test
    fun `liberar responde na hora e a tela acompanha a operacao`() {
        val fila = mutableListOf<Runnable>()
        val controller = controller { fila += it }
        whenever(decisoes.validar(717, " Devolver  ao cliente ", listOf("C1", "C2"))).doReturn("Devolver ao cliente")
        val resposta = controller.liberar(717, PedidoLiberacaoContrato(" Devolver  ao cliente ", listOf("C2", "C1", "C2")), admin)
        assertEquals(202, resposta.statusCode.value())
        val operacao = resposta.body!!
        assertEquals(listOf("DECISAO_CONTRATO", 717, SituacaoOperacao.PENDENTE), listOf(operacao.tipo, operacao.contrato, operacao.situacao))
        assertFalse("Devolver" in operacao.id)
        verify(decisoes, never()).registrar(any(), any(), any(), any())
        // o mesmo pedido enquanto roda: a mesma operacao, uma gravacao
        assertEquals(operacao.id, controller.liberar(717, PedidoLiberacaoContrato(" Devolver  ao cliente ", listOf("C1", "C2")), admin).body!!.id)
        assertEquals(1, fila.size)

        fila.single().run()
        verify(decisoes).registrar(717, "Devolver ao cliente", admin, listOf("C1", "C2"))
        assertEquals(SituacaoOperacao.CONCLUIDO, controller.operacaoDecisao(717, operacao.id, admin).situacao)
        assertEquals(404, assertThrows<ResponseStatusException> { controller.operacaoDecisao(22, operacao.id, admin) }.statusCode.value())

        // terminada, repetir grava de novo (o Code fixo evita a duplicata), e outro texto e outra operacao
        assertEquals(202, controller.liberar(717, PedidoLiberacaoContrato(" Devolver  ao cliente ", listOf("C1", "C2")), admin).statusCode.value())
        assertEquals(2, fila.size)
        whenever(decisoes.validar(717, "Outra decisao", emptyList())).doReturn("Outra decisao")
        assertNotEquals(operacao.id, controller.liberar(717, PedidoLiberacaoContrato("Outra decisao"), admin).body!!.id)
    }

    /** Pela rota: chamando o metodo direto nao se ve qual handler responde. */
    @Test
    fun `operacao desconhecida e 404, sem alerta no Telegram`() {
        val telegram = mock<TelegramRequestService>()
        val mvc = MockMvcBuilders.standaloneSetup(controller { })
            .setControllerAdvice(VendaFuturaStatusHandler(), ControllerAdviceExceptionHandler(mock(), telegram, mock())).build()
        listOf("contratos-excluidos/717/operacoes/x", "C3-60689/operacao").forEach {
            mvc.perform(get("/correcao-pendencias/$it").principal(admin)).andExpect(status().isNotFound)
                .andExpect(jsonPath("$.mensagem").value("Operação não encontrada"))
        }
        verifyNoInteractions(telegram)
    }

    @Test
    fun `pedido invalido e recusado na hora, sem operacao`() {
        val fila = mutableListOf<Runnable>()
        whenever(decisoes.validar(any(), anyOrNull(), any())).doThrow(IllegalArgumentException("Escreva a decisão"))
        assertThrows<IllegalArgumentException> { controller { fila += it }.liberar(717, PedidoLiberacaoContrato("x"), admin) }
        assertTrue(fila.isEmpty())
        verify(decisoes, never()).registrar(any(), any(), any(), any())
    }

    @Test
    fun `falha da gravacao chega na operacao com o codigo, e a lista e lida de novo`() {
        demorar()
        val controller = controller { it.run() }
        whenever(decisoes.validar(any(), anyOrNull(), any())).doReturn("Devolver ao cliente")
        listOf(OperacaoNaoGravadaException("O SAP recusou") to "NADA_GRAVADO", OperacaoIncertaException("Consulte a lista") to "RESULTADO_INCERTO",
            IllegalArgumentException("Ainda não foram feitas no SAP") to null).forEach { (erro, codigo) ->
            doThrow(erro).whenever(decisoes).registrar(any(), any(), any(), any())
            val operacao = controller.liberar(717, PedidoLiberacaoContrato("Devolver ao cliente"), admin).body!!
            assertEquals(listOf(SituacaoOperacao.ERRO, codigo, erro.message), listOf(operacao.situacao, operacao.codigo, operacao.mensagem))
        }
        doThrow(RuntimeException("odbc fora")).whenever(decisoes).registrar(any(), any(), any(), any())
        assertEquals("RESULTADO_DESCONHECIDO", controller.liberar(717, PedidoLiberacaoContrato("Devolver ao cliente"), admin).body!!.codigo)
        tela.prazo = longo
        doReturn(listOf(linha(22))).whenever(decisoes).listar()
        assertEquals(listOf(22), tela.listar().map { it.contrato })
    }

    private fun controller(executor: Executor): CorrecaoPendenciaController {
        val redis = StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java)
        return CorrecaoPendenciaController(mock(),
            ExecutorOperacoesVendaFutura(RedisOperacaoStore(redis), TravaContratoVendaFutura(redis, true), executor), tela)
    }

    private fun esperar(condicao: () -> Boolean) { while (!condicao()) Thread.sleep(5) }
}
