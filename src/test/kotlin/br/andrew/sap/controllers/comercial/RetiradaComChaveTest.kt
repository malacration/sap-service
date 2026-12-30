package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.dto.AutorizacaoPendenteDto
import br.andrew.sap.model.exceptions.CreditException
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.futura.ItemRetirada
import br.andrew.sap.model.sap.documents.futura.PedidoRetirada
import br.andrew.sap.model.sap.sistema.ErrorMsg
import br.andrew.sap.model.sap.sistema.SapError
import br.andrew.sap.model.sap.sistema.SapMessage
import br.andrew.sap.services.comercial.operacao.OperacaoIndisponivelException
import br.andrew.sap.services.comercial.operacao.OperacaoStore
import br.andrew.sap.services.comercial.operacao.RedisOperacaoStore
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.odbc.SqlResource
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.server.ResponseStatusException
import java.time.Duration

/** Retirada repetida com a mesma chave: nunca uma segunda cotacao enquanto a primeira pode existir. */
class RetiradaComChaveTest {
    private val store: OperacaoStore = RedisOperacaoStore(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java))
    private val odbc = mock<OdbcClient>()
    private val cotacoes = mock<QuotationsService>()
    private val retirada = RetiradaComChave(store, odbc, cotacoes)
    private val usuario = User("7", "Vendedor", UserOriginEnum.SalePerson, "v", "", "", listOf(2), listOf("vendedor"))
    private var gravacoes = 0
    private var autorizacao = 3
    private var novas = listOf<Map<String, Any?>>()

    init {
        whenever(odbc.consultar(any(), any(), any())).thenAnswer {
            if (it.getArgument<String>(0).contains("QUT1")) QueryResponse(rows = novas)
            else QueryResponse(rows = listOf(mapOf("Cotacao" to 500, "Autorizacao" to autorizacao)))
        }
        whenever(cotacoes.getById(any<Int>())).thenAnswer { odata(it.getArgument(0)) }
    }

    private fun odata(id: Int) = OData(linkedMapOf("value" to
        """{"CardCode":"C1","DocEntry":$id,"DocNum":"9001","BPL_IDAssignedToInvoice":"2","DocumentLines":[]}"""))
    private fun cotacao(id: Int): ResponseEntity<Any> = ResponseEntity.ok(odata(id).tryGetValue<Document>())
    private fun pedido(quantidade: Double = 1.0, chave: String? = "chave-0001") =
        PedidoRetirada(690, listOf(ItemRetirada("A", quantidade, 0)), "FAZENDA", chave)
    private fun enviar(pedido: PedidoRetirada = pedido(), sap: () -> ResponseEntity<Any> = { cotacao(501) }) =
        retirada.executar(pedido, usuario) { gravando -> gravando(); gravacoes++; sap() }
    private fun perder() { assertThrows<RetiradaIncertaException> { enviar { throw ResourceAccessException("read timed out") } } }
    private fun docEntry(r: RetiradaCriada) = (r.resposta.body as Document).docEntry

    @Test fun `sem chave cada pedido grava, como antes`() {
        repeat(2) { assertTrue(enviar(pedido(chave = null)).nova) }
        assertEquals(2, gravacoes)
        verifyNoInteractions(odbc)
    }

    @Test fun `repetida devolve a mesma cotacao e nao e nova`() {
        assertTrue(enviar().nova)
        val repetida = enviar()
        assertEquals(501, docEntry(repetida))
        assertFalse(repetida.nova)
        assertEquals(1, gravacoes)
    }

    @Test fun `retida para autorizacao repete o 202 com o mesmo numero e motivo`() {
        enviar { ResponseEntity.accepted().body(AutorizacaoPendenteDto(12, "Frete manual")) }
        val repetida = enviar().resposta
        assertEquals(HttpStatus.ACCEPTED, repetida.statusCode)
        assertEquals(AutorizacaoPendenteDto(12, "Frete manual"), repetida.body)
        assertEquals(1, gravacoes)
    }

    @Test fun `mesma chave com outros itens - 409, chave invalida - 400`() {
        enviar()
        assertEquals(HttpStatus.CONFLICT, assertThrows<ResponseStatusException> { enviar(pedido(2.0)) }.statusCode)
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows<ResponseStatusException> { enviar(pedido(chave = "x")) }.statusCode)
        assertEquals(1, gravacoes)
    }

    @Test fun `recusa antes de gravar ou do proprio SAP libera a chave`() {
        assertThrows<IllegalStateException> { retirada.executar(pedido(), usuario) { throw IllegalStateException("saldo") } }
        assertThrows<HttpClientErrorException> { enviar { throw HttpClientErrorException(HttpStatus.BAD_REQUEST) } }
        assertEquals(501, docEntry(enviar()))
    }

    @Test fun `gravacao que nem saiu nao fica incerta, e a repeticao grava na hora`() {
        val erro = assertThrows<br.andrew.sap.services.abstracts.SapIndisponivelException> { enviar { throw org.springframework.web.client.ResourceAccessException("I/O error", java.net.ConnectException("Connection refused")) } }
        assertEquals("NADA_GRAVADO", erro.codigo)
        assertEquals(503, VendaFuturaStatusHandler().sapIndisponivel(erro).statusCode.value())
        assertEquals(501, docEntry(enviar()))
    }

    @Test fun `resposta perdida - a repeticao acha a cotacao que entrou, mesmo com a quantidade arredondada`() {
        assertThrows<RetiradaIncertaException> { enviar(pedido(1.2345678)) { throw ResourceAccessException("read timed out") } }
        novas = listOf(mapOf("DocEntry" to 505, "Item" to "B", "Quantidade" to "1.2346"), mapOf("DocEntry" to 506, "Item" to "A", "Quantidade" to "1.2346"))
        val achada = enviar(pedido(1.2345678))
        assertEquals(506, docEntry(achada))
        assertTrue(achada.nova, "o historico ainda nao tem o evento")
        assertFalse(enviar(pedido(1.2345678)).nova)
        assertEquals(1, gravacoes)
    }

    @Test fun `resposta perdida e nada no SAP - espera a carencia e so depois grava`() {
        perder()
        assertThrows<RetiradaIncertaException> { enviar() }
        assertEquals(1, gravacoes)
        retirada.carencia = Duration.ZERO
        assertEquals(501, docEntry(enviar()))
        assertEquals(2, gravacoes)
    }

    @Test fun `resposta perdida com autorizacao nova no SAP continua incerta`() {
        perder()
        retirada.carencia = Duration.ZERO
        autorizacao = 4
        assertThrows<RetiradaIncertaException> { enviar() }
        assertEquals(1, gravacoes)
    }

    @Test fun `sem conseguir registrar o inicio nada e gravado`() {
        val fora = mock<OperacaoStore>()
        whenever(fora.criar(any())).thenReturn(true)
        doThrow(OperacaoIndisponivelException(IllegalStateException("redis"))).whenever(fora).salvar(any())
        assertThrows<OperacaoIndisponivelException> {
            RetiradaComChave(fora, odbc, cotacoes).executar(pedido(), usuario) { gravando -> gravando(); gravacoes++; cotacao(501) }
        }
        assertEquals(0, gravacoes)
    }

    @Test fun `recusa por credito segue como veio, e a repeticao nao cria outro rascunho nem depois da carencia`() {
        val credito = CreditException(SapError(ErrorMsg("-2028", SapMessage("pt-BR", "credito"))), "/b1s/v1/Drafts(77)")
        assertSame(credito, assertThrows<CreditException> { enviar { throw credito } })
        retirada.carencia = Duration.ZERO
        assertThrows<RetiradaIncertaException> { enviar() }
        assertEquals(1, gravacoes)
        // aprovado, o rascunho vira a cotacao
        novas = listOf(mapOf("DocEntry" to 506, "Item" to "A", "Quantidade" to "1"))
        assertEquals(506, docEntry(enviar()))
        assertEquals(1, gravacoes)
    }

    @Test fun `cotacao cancelada nao conta como a da tentativa sem resposta`() {
        val sql = SqlResource.carregar("odbc/retiradas-depois.sql")
        assertTrue("c.\"CANCELED\" = 'N'" in sql, sql)
    }

    @Test fun `log do resultado incerto traz a chave inteira`() {
        val log = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(RetiradaComChave::class.java) as Logger
        logger.addAppender(log)
        try {
            val chave = "a".repeat(64)
            assertThrows<RetiradaIncertaException> { enviar(pedido(chave = chave)) { throw ResourceAccessException("read timed out") } }
            assertEquals("Retirada retirada:690:$chave sem resultado conhecido", log.list.single().formattedMessage)
        } finally { logger.detachAppender(log) }
    }
}
