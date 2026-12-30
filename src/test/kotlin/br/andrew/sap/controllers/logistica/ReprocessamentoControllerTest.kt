package br.andrew.sap.controllers.logistica

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.calculadora.Receita
import br.andrew.sap.model.calculadora.ReceitaLinhas
import br.andrew.sap.model.estoque.EntradaSaidaEstoque
import br.andrew.sap.model.exceptions.SapGenericException
import br.andrew.sap.model.producao.Reprocessamento
import br.andrew.sap.model.sap.sistema.ErrorMsg
import br.andrew.sap.model.sap.sistema.SapError
import br.andrew.sap.model.sap.sistema.SapMessage
import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.comercial.ProductTreesService
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.inventory.InventoryGenEntries
import br.andrew.sap.services.inventory.InventoryGenExits
import br.andrew.sap.services.journal.JournalEntriesService
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientException
import java.math.BigDecimal
import java.net.ConnectException
import java.net.SocketTimeoutException

/** A saida ja foi gravada quando a entrada falha: o estorno so vale quando e certo que a entrada nao entrou. */
class ReprocessamentoControllerTest {
    private val entradas = mock<InventoryGenEntries>()
    private val saidas = mock<InventoryGenExits>()
    private val diario = mock<JournalEntriesService>()
    private val receitas = mock<ProductTreesService>()
    private val controller = ReprocessamentoController(entradas, saidas, diario, mock(), receitas, "1.1.3", "PAC")
    private val pedido = Reprocessamento("PAC1", "10", "500.01", "GRA1", listOf())
    /** O que foi enviado como entrada de estoque, pela observacao. */
    private val enviados = mutableListOf<String>()

    private fun dado(valor: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(valor)))

    init {
        whenever(saidas.save(any())).thenReturn(OData(linkedMapOf("TransNum" to 70, "DocNum" to 321)))
        whenever(diario.getById("70")).thenReturn(dado(JournalEntry(listOf(JournalEntryLines("1.1.3", 0.0, 100.0, 2)), "saida")))
        whenever(receitas.getById("PAC1")).thenReturn(dado(Receita("PAC1", 1.0, "Produto", mutableListOf(ReceitaLinhas("GRA1", BigDecimal("2"), "Grao", "500.02")))))
    }

    private val perdida = ResourceAccessException("Read timed out", SocketTimeoutException("Read timed out"))
    private val semConexao = ResourceAccessException("I/O error", ConnectException("Connection refused"))
    private val recusa = SapGenericException(SapError(ErrorMsg("-10", SapMessage("pt-br", "lote invalido"))))
    private fun assertMensagem(erro: Exception, vararg partes: String) = partes.forEach { assertTrue(it in erro.message!!, erro.message) }

    private fun aoGravarEntrada(falha: Throwable?, noEstorno: Throwable? = null) = doAnswer {
        val memo = it.getArgument<EntradaSaidaEstoque>(0).JournalMemo!!.substringBefore(" ")
        enviados += memo
        if (memo == "Entrada" && falha != null) throw falha
        if (memo == "Estorno" && noEstorno != null) throw noEstorno
        OData(linkedMapOf("DocEntry" to 9))
    }.whenever(entradas).save(any())

    @Test
    fun `entrada sem confirmacao nao estorna a saida, e a mensagem manda conferir no SAP`() {
        listOf(ResourceAccessException("Read timed out", SocketTimeoutException("Read timed out")),
            HttpServerErrorException(HttpStatus.GATEWAY_TIMEOUT), HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR),
            RestClientException("resposta cortada no meio")).forEach { falha ->
            enviados.clear()
            aoGravarEntrada(falha)
            val erro = assertThrows<OperacaoIncertaException> { controller.reprocessar(pedido) }
            assertEquals(listOf("Entrada"), enviados, "$falha")
            listOf("Nº 321", "GRA1", "confira no SAP", "Não repita", "Entrada Reprocessamento de Produtos ${pedido.id}")
                .forEach { assertTrue(it in erro.message!!, erro.message) }
            assertSame(falha, erro.cause)
        }
    }

    @Test
    fun `recusa do SAP estorna a saida como antes`() {
        listOf(SapGenericException(SapError(ErrorMsg("-10", SapMessage("pt-br", "lote invalido")))),
            HttpClientErrorException(HttpStatus.BAD_REQUEST)).forEach { recusa ->
            enviados.clear()
            aoGravarEntrada(recusa)
            assertSame(recusa, assertThrows<Exception> { controller.reprocessar(pedido) })
            assertEquals(listOf("Entrada", "Estorno"), enviados)
        }
    }

    @Test
    fun `falha antes de enviar a entrada estorna a saida, mesmo por falta de resposta`() {
        aoGravarEntrada(null)
        val falha = ResourceAccessException("Read timed out")
        doAnswer { throw falha }.whenever(receitas).getById("PAC1")
        assertSame(falha, assertThrows<Exception> { controller.reprocessar(pedido) })
        assertEquals(listOf("Estorno"), enviados)
    }

    @Test
    fun `saida sem confirmacao para tudo e manda conferir a saida`() {
        aoGravarEntrada(null)
        doAnswer { throw perdida }.whenever(saidas).save(any())
        val erro = assertThrows<OperacaoIncertaException> { controller.reprocessar(pedido) }
        assertMensagem(erro, "PAC1", "Não repita", "confira no SAP", "\"Saida Reprocessamento de Produtos ${pedido.id}\"")
        assertSame(perdida, erro.cause)
        assertEquals(emptyList<String>(), enviados)
    }

    @Test
    fun `saida recusada ou que nem saiu nao pede conferencia`() {
        doAnswer { throw recusa }.whenever(saidas).save(any())
        assertSame(recusa, assertThrows<Exception> { controller.reprocessar(pedido) })
        doAnswer { throw semConexao }.whenever(saidas).save(any())
        assertThrows<SapIndisponivelException> { controller.reprocessar(pedido) }
        assertEquals(emptyList<String>(), enviados)
    }

    @Test
    fun `entrada que nem saiu estorna`() {
        aoGravarEntrada(semConexao)
        assertSame(semConexao, assertThrows<Exception> { controller.reprocessar(pedido) })
        assertEquals(listOf("Entrada", "Estorno"), enviados)
    }

    @Test
    fun `estorno recusado ou que nem saiu manda estornar a saida, com o erro da entrada`() {
        listOf(HttpClientErrorException(HttpStatus.BAD_REQUEST), semConexao).forEach { noEstorno ->
            val recusa = SapGenericException(SapError(ErrorMsg("-10", SapMessage("pt-br", "lote invalido"))))
            aoGravarEntrada(recusa, noEstorno)
            val erro = assertThrows<OperacaoIncertaException> { controller.reprocessar(pedido) }
            assertMensagem(erro, "Nº 321", "lote invalido", "estorno da saída não foi gravado", "\"Saida Reprocessamento de Produtos ${pedido.id}\"")
            assertSame(recusa, erro.cause)
            assertEquals(listOf(noEstorno), recusa.suppressed.toList())
        }
    }

    @Test
    fun `estorno sem confirmacao manda conferir o estorno`() {
        aoGravarEntrada(recusa, perdida)
        val erro = assertThrows<OperacaoIncertaException> { controller.reprocessar(pedido) }
        assertMensagem(erro, "Nº 321", "lote invalido", "não confirmou o estorno", "\"Estorno Reprocessamento de Produtos ${pedido.id}\"")
        assertSame(recusa, erro.cause)
    }

    @Test
    fun `leitura presa antes do estorno manda estornar, pois nada do estorno saiu`() {
        aoGravarEntrada(recusa)
        val lancamento = diario.getById("70")
        whenever(diario.getById("70")).thenReturn(lancamento).thenThrow(perdida)
        assertMensagem(assertThrows<OperacaoIncertaException> { controller.reprocessar(pedido) }, "Nº 321", "estorno da saída não foi gravado")
        assertEquals(listOf("Entrada"), enviados)
    }

    @Test
    fun `sem falha grava a entrada e nao estorna`() {
        aoGravarEntrada(null)
        controller.reprocessar(pedido)
        assertEquals(listOf("Entrada"), enviados)
    }

    @Test
    fun `codigo de produto com quebra de linha nao cria outra linha no log, e a mensagem da tela nao muda`() {
        val log = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = controller.logger as Logger
        logger.addAppender(log)
        try {
            whenever(saidas.save(any())).thenThrow(perdida)
            val erro = assertThrows<OperacaoIncertaException> { controller.reprocessar(Reprocessamento("PAC1\r\nERROR falso", "10", "500.01", "GRA1", listOf())) }
            assertTrue("PAC1\r\nERROR falso" in erro.message!!)
            val linha = log.list.single().formattedMessage
            assertTrue("PAC1  ERROR falso" in linha && linha.none { it.isISOControl() }, linha)
            assertTrue(linha.endsWith("a operação pode ser repetida."), linha)
        } finally { logger.detachAppender(log) }
    }
}
