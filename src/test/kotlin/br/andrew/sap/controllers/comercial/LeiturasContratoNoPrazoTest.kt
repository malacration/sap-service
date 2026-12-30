package br.andrew.sap.controllers.comercial

import br.andrew.sap.controllers.documents.DownPaymentController
import br.andrew.sap.controllers.documents.FutureDeliverySalesController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.ItemTroca
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.LeiturasContratoNoPrazo
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.VinculoAdiantamentoService
import br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.comercial.troca.TrocaContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Lista e abertura do contrato: a leitura que passa do prazo vira 409 EM_ANDAMENTO e a repeticao recebe o resultado dela. */
@Timeout(30)
class LeiturasContratoNoPrazoTest {
    private val trava = travaLocal()
    private val leituras = LeiturasContratoNoPrazo(trava)
    private val contratos = mock<ContratoVendaFuturaService>()
    private val troca = mock<TrocaContratoService>()
    private val vinculo = mock<VinculoAdiantamentoService>()
    private val lidas = AtomicInteger()

    private fun usuario(id: String = "7", vararg papeis: String = arrayOf("vendedor"), vendedor: Int? = null) =
        User(id, "V", UserOriginEnum.SalePerson, "v", "", "", listOf(2), papeis.toList()).also { it.salesPersonCode = vendedor }

    private fun mvc(l: LeiturasContratoNoPrazo) = MockMvcBuilders.standaloneSetup(
        ContratoVendaFuturaController(contratos, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(),
            mock(), 9, mock(), mock(), mock(), mock()).also { it.leituras = l; it.leitura = mock(); it.lista = mock() },
        DownPaymentController(mock(), 0.0).also { it.leituras = l; it.leitura = mock() },
        FutureDeliverySalesController(mock(), mock(), mock(), mock(), mock(), l, mock()),
        EnderecosEntregaContratoController(mock(), contratos, l),
        NegociacaoContratoController(mock(), l, mock()), SobraAdiantamentoVendaFuturaController(mock(), l), ItensDevolucaoEntregaController(mock(), l),
        DevolucaoEntregaVendaFuturaController(mock(), mock(), mock(), l), TrocaContratoController(troca, contratos, l),
        VinculoAdiantamentoController(vinculo, mock(), mock(), mock(), contratos, l),
    ).setControllerAdvice(ConsultaEmAndamentoHandler(), VendaFuturaStatusHandler())
        .setMessageConverters(StringHttpMessageConverter(Charsets.UTF_8), JacksonMappers.springHttpConverter()).build()

    /** Comeca uma leitura que passa do prazo; o retorno a deixa terminar. */
    private fun atrasar(consulta: (() -> String) -> String): () -> Unit {
        val sap = CountDownLatch(1)
        val terminou = CountDownLatch(1)
        leituras.prazo = Duration.ofMillis(50)
        assertThrows<ConsultaEmAndamentoException> { consulta { sap.await(); "leitura ${lidas.incrementAndGet()}".also { terminou.countDown() } } }
        leituras.prazo = Duration.ofSeconds(10)
        return { sap.countDown(); terminou.await() }
    }
    private fun nova() = "leitura ${lidas.incrementAndGet()}"

    @Test fun `o prazo cabe no corte do proxy`() = assertTrue(LeiturasContratoNoPrazo(trava).prazo <= Duration.ofMillis(1300))

    @Test fun `todas as rotas respondem 409 com o codigo quando a leitura demora`() {
        val lenta = mock<LeiturasContratoNoPrazo>()
        whenever(lenta.contrato<Any?>(any(), any(), anyOrNull(), anyOrNull(), any())).thenThrow(ConsultaEmAndamentoException())
        whenever(lenta.lista<Any?>(any(), any(), any())).thenThrow(ConsultaEmAndamentoException())
        val rotas = mvc(lenta)
        listOf(get("/contrato-venda-futura"), get("/contrato-venda-futura/vendedores"), post("/contrato-venda-futura/nextlink").contentType(MediaType.TEXT_PLAIN).content("x"),
            get("/contrato-venda-futura/1"), get("/contrato-venda-futura/1/produtos"), get("/contrato-venda-futura/1/saldo"), get("/contrato-venda-futura/entregas/1"),
            get("/contrato-venda-futura/pendentes-baixa/1"), get("/down-payment/contrato-venda-futura/1"), get("/future-sales/pedidos/1"),
            get("/contrato-venda-futura/1/enderecos-entrega"), get("/contrato-venda-futura/1/negociacao"),
            get("/contrato-venda-futura/1/historico"), get("/contrato-venda-futura/1/sobras-adiantamento"),
            get("/contrato-venda-futura/1/adiantamentos/candidatos"), get("/contrato-venda-futura/1/adiantamentos/equalizacao/previa"),
            get("/contrato-venda-futura/1/entregas/5/devolucao/itens"), corpo(post("/contrato-venda-futura/1/entregas/5/devolucao/previa"), DEVOLUCAO),
            corpo(post("/contrato-venda-futura/troca/previa"), TROCA),
        ).forEach {
            val r = rotas.perform(it.principal(usuario("1", "admin"))).andReturn()
            val corpo = JacksonMappers.kotlin().readTree(r.response.getContentAsString(Charsets.UTF_8))
            assertEquals(409, r.response.status, r.request.requestURI)
            assertEquals("EM_ANDAMENTO", corpo.get("codigo").asText())
            assertTrue("demorando" in corpo.get("mensagem").asText() && "demorando" in corpo.get("message").asText())
        }
    }

    @Test fun `pela rota, repetir o pedido recebe a mesma leitura`() {
        val sap = CountDownLatch(1)
        val contrato = Contrato(10, "C1", mutableListOf<Item>(), 7, "Cliente", 2).also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenAnswer { sap.await(); OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))) }
        val rotas = mvc(leituras)
        fun status() = rotas.perform(get("/contrato-venda-futura/1/produtos").principal(usuario())).andReturn().response.status
        leituras.prazo = Duration.ofMillis(100)
        repeat(2) { assertEquals(409, status()) }
        sap.countDown(); leituras.prazo = Duration.ofSeconds(10)
        assertEquals(200, status())
        verify(contratos, times(1)).getById(1)
    }

    @Test fun `numero de contrato invalido e 400`() =
        assertEquals(400, mvc(leituras).perform(get("/contrato-venda-futura/abc").principal(usuario())).andReturn().response.status)

    @Test fun `leitura atrasada e descartada quando a trava do contrato foi solta depois que ela comecou`() {
        val terminar = atrasar { leituras.contrato("produtos", 1, consultar = it) }
        trava.executar(1) { }
        terminar()
        assertEquals("leitura 2", leituras.contrato("produtos", 1, consultar = ::nova))
    }

    @Test fun `gravacao em outro contrato nao descarta a leitura deste, mas descarta a da lista`() {
        val contrato = atrasar { leituras.contrato("produtos", 1, consultar = it) }
        val lista = atrasar { leituras.lista(usuario(), listOf("aberto"), it) }
        trava.executar(2) { }
        contrato(); lista()
        assertEquals("leitura 1", leituras.contrato("produtos", 1, consultar = ::nova))
        assertEquals("leitura 3", leituras.lista(usuario(), listOf("aberto"), ::nova))
    }

    @Test fun `gravacao enquanto a consulta espera pela leitura atrasada tambem a descarta`() {
        val terminar = atrasar { leituras.contrato("produtos", 1, consultar = it) }
        val esperando = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { leituras.contrato("produtos", 1, consultar = ::nova) } }
        Thread.sleep(200)
        trava.executar(1) { }
        terminar()
        assertTrue(esperando.get().exceptionOrNull() is ConsultaEmAndamentoException)
        assertEquals("leitura 2", leituras.contrato("produtos", 1, consultar = ::nova))
    }

    /** Leituras com um Redis que so responde quando [liberado] abre; antes de [lento] ele responde na hora. */
    private inner class RedisLento {
        val lento = java.util.concurrent.atomic.AtomicBoolean()
        val liberado = CountDownLatch(1)
        val perguntas = AtomicInteger()
        private val template = mock<StringRedisTemplate>().also {
            whenever(it.getExpire(any<String>(), any())).thenAnswer { perguntas.incrementAndGet(); if (lento.get()) liberado.await(); -2L }
        }
        val leituras = LeiturasContratoNoPrazo(TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>().also {
            whenever(it.ifAvailable).thenReturn(template)
        }))

        fun ler(consultar: () -> String) = leituras.contrato("produtos", 1, consultar = consultar)

        /** 409 dentro do prazo, e nao quando o Redis resolver responder. */
        fun emAndamento(consultar: () -> String) {
            leituras.prazo = Duration.ofMillis(300)
            val inicio = System.nanoTime()
            assertThrows<ConsultaEmAndamentoException> { ler(consultar) }
            val ms = Duration.ofNanos(System.nanoTime() - inicio).toMillis()
            assertTrue(ms < 1500, "levou $ms ms com prazo de 300 ms")
        }
    }

    @Test fun `redis lento antes da espera e 409 no prazo, e a leitura pronta sai quando ele confirma`() {
        val redis = RedisLento()
        val sap = CountDownLatch(1)
        redis.emAndamento { sap.await(); nova() }
        sap.countDown()
        redis.lento.set(true)
        repeat(2) { redis.emAndamento(::nova) }
        redis.liberado.countDown()
        redis.leituras.prazo = Duration.ofSeconds(10)
        assertEquals("leitura 1", redis.ler(::nova))
    }

    @Test fun `redis lento depois da espera nao deixa sair a leitura sem confirmar`() {
        val redis = RedisLento()
        val sap = CountDownLatch(1)
        redis.emAndamento { sap.await(); nova() }
        redis.leituras.prazo = Duration.ofSeconds(1)
        val inicio = System.nanoTime()
        val esperando = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { redis.ler(::nova) } }
        while (redis.perguntas.get() < 1) Thread.sleep(5)   // a primeira pergunta passou: agora espera pela leitura
        Thread.sleep(100)
        redis.lento.set(true)
        sap.countDown()
        assertTrue(esperando.get().exceptionOrNull() is ConsultaEmAndamentoException)
        assertTrue(Duration.ofNanos(System.nanoTime() - inicio) < Duration.ofSeconds(3))
        assertEquals(2, redis.perguntas.get())
        redis.liberado.countDown()
        redis.leituras.prazo = Duration.ofSeconds(10)
        assertEquals("leitura 1", redis.ler(::nova))
    }

    @Test fun `cada rota e cada contrato tem a sua leitura`() {
        val terminar = atrasar { leituras.contrato("produtos", 1, consultar = it) }
        assertEquals("leitura 1", leituras.contrato("entregas", 1, consultar = ::nova))
        assertEquals("leitura 2", leituras.contrato("produtos", 2, consultar = ::nova))
        terminar()
    }

    @Test fun `a lista atrasada so vai para quem pediu, com o mesmo recorte e os mesmos filtros`() {
        val terminar = atrasar { leituras.lista(usuario("7"), listOf("aberto"), it) }
        listOf(usuario("8"), usuario("7", "vendedor_admin"), usuario("7", vendedor = 9), usuario("7").also { it.bussinesPlace = listOf(4) },
            User("7", "V", UserOriginEnum.EmployeesInfo, "v", "", "", listOf(2), listOf("vendedor")))
            .forEachIndexed { i, outro -> assertEquals("leitura ${i + 1}", leituras.lista(outro, listOf("aberto"), ::nova)) }
        assertEquals("leitura 6", leituras.lista(usuario("7"), listOf("concluido"), ::nova))
        terminar()
        assertEquals("leitura 7", leituras.lista(usuario("7"), listOf("aberto"), ::nova))
    }

    private fun corpo(rota: MockHttpServletRequestBuilder, json: String) = rota.contentType(MediaType.APPLICATION_JSON).content(json)

    @Test fun `previa com outro pedido nao recebe a leitura atrasada, e o mesmo pedido montado de novo recebe`() {
        fun pedido(quantidade: Double) = PedidoTroca("1", listOf(ItemTroca("A", quantidade, 10.0, 0)))
        val terminar = atrasar { leituras.contrato("previa-troca", 1, listOf("7", pedido(5.0)), consultar = it) }
        assertEquals("leitura 1", leituras.contrato("previa-troca", 1, listOf("7", pedido(6.0)), consultar = ::nova))
        assertEquals("leitura 2", leituras.contrato("previa-troca", 1, listOf("8", pedido(5.0)), consultar = ::nova))
        terminar()
        assertEquals("leitura 3", leituras.contrato("previa-troca", 1, listOf("7", pedido(5.0)), consultar = ::nova))
        assertEquals(3, lidas.get())
    }

    @Test fun `quem nao pode ver o contrato e barrado mesmo com a leitura de outro pronta`() {
        val sap = CountDownLatch(1)
        val contrato = Contrato(10, "C1", mutableListOf<Item>(), 7, "Cliente", 2).also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(vinculo.previa(any(), any())).thenAnswer { sap.await(); null }
        val rotas = mvc(leituras)
        fun status(filial: Int, substituir: String = "10") = rotas.perform(get("/contrato-venda-futura/1/adiantamentos/candidatos?substituir=$substituir")
            .principal(usuario("9", "vf_adiantamento").also { it.bussinesPlace = listOf(filial) })).andReturn().response.status
        leituras.prazo = Duration.ofSeconds(1)   // cabe a leitura do contrato, que o acesso faz
        assertEquals(409, status(2))
        sap.countDown(); leituras.prazo = Duration.ofSeconds(10)
        assertEquals(403, status(3))
        assertEquals(200, status(2))
        verify(vinculo, times(1)).previa(1, listOf(10))
        assertEquals(200, status(2, "11"))
        verify(vinculo, times(1)).previa(1, listOf(11))
    }

    private companion object {
        const val DEVOLUCAO = """{"chave":"chave-0001","linhas":[{"linha":0,"item":"A","quantidade":1,"lotes":[]}]}"""
        const val TROCA = """{"docEntry":"1","itemSaida":[{"itemCode":"A","quantidade":1,"precoNegociado":10,"LineId":0}]}"""
    }
}
