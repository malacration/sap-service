package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.logistica.Carregamento
import br.andrew.sap.model.logistica.CarregamentoDto
import br.andrew.sap.model.logistica.CarregamentoLinha
import br.andrew.sap.model.producao.BatchStock
import br.andrew.sap.model.sap.BatchesGroupByItemCode
import br.andrew.sap.model.sap.documents.Delivery
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.sistema.SequenceCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DeliveryService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.PlanoDeGeracao
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.web.client.HttpServerErrorException
import org.springframework.http.HttpStatus
import org.springframework.web.client.ResourceAccessException
import java.net.SocketTimeoutException
import java.time.Duration

/** A resposta do lote de notas se perde: a ordem 5 nao gera de novo ate se saber o que o SAP gravou. */
class CarregamentoEnvioIncertoTest {
    private val ordens = mock<CarregamentoService>()
    private val pedidos = mock<OrdersService>()
    private val lote = mock<BatchService>()
    private val notas = mock<InvoiceService>()
    private val entregas = mock<DeliveryService>()
    private val trava = travaLocal()
    private val controller = CarregamentoController(ordens, mock(), notas, entregas, pedidos, lote, mock(), mock(), mock(), mock(), mock(), true)
        .also { it.travaCarregamento = trava }
    private val queda = ResourceAccessException("I/O error", SocketTimeoutException("Read timed out"))

    init {
        noSap()
        whenever(ordens.getById("5")).thenReturn(ordemAberta())
        whenever(ordens.getByIdComEtag(eq(5), anyOrNull())).thenReturn(ordemAberta() to "e")
        whenever(ordens.updateIfMatch(any(), any(), anyOrNull())).thenReturn(true)
        whenever(ordens.planoDeGeracao(5)).thenReturn(PlanoDeGeracao(setOf(7 to 0), listOf(), listOf()))
        whenever(ordens.procuraSequenceCode(any())).thenReturn(listOf(SequenceCode(1)))
        whenever(pedidos.getAll(eq(OrderSales::class.java), any<Filter>())).thenAnswer { listOf(pedido()) }
    }

    /** Novo a cada leitura, como no SAP: montar a nota muda o pedido lido. */
    private fun pedido(): OrderSales {
        val linha = Product("PAC1", "10", "1").also { it.DocEntry = 7; it.LineNum = 0; it.U_ORD_CARREGAMENTO = 5; it.LineStatus = "bost_Open" }
        return OrderSales("C1", "2026-12-01", listOf(linha), "2").also { it.DocEntry = "7"; it.docNum = "107"
            it.DocumentStatus = DocumentStatus.bost_Open; it.docObjectCode = DocumentTypes.oOrders }
    }
    private fun ordemAberta() = OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto"))
    private fun nota(id: Int) = Invoice("C1", null, listOf(), "2").also { it.docEntry = id; it.docNum = "$id"; it.docObjectCode = DocumentTypes.oInvoices }
    private fun noSap(vararg ids: Int) {
        whenever(notas.getAll(eq(Document::class.java), any<Filter>())).thenReturn(ids.map(::nota))
        whenever(entregas.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf())
    }
    private fun loteResponde(resposta: () -> List<BatchResponse>) { doAnswer { resposta() }.whenever(lote).run(any<BatchList>()) }
    private fun gerar(lotes: List<BatchesGroupByItemCode> = listOf()) = controller.saveForAngular(5, lotes, null)
    private fun incerto(acao: () -> Unit = { gerar() }) = assertThrows<OperacaoIncertaException> { acao() }.also {
        assertTrue(it.message!!.startsWith("Resultado não confirmado") && "recusad" !in it.message!!, it.message)
    }
    private fun acoes() = argumentCaptor<Any>().also { verify(ordens, atLeastOnce()).update(it.capture(), eq("5")) }.allValues
        .mapNotNull { (it as Map<*, *>)["U_acao"]?.toString() }

    @Test
    fun `PIX pago sem baixa confirmada segura a nota, e baixado antes entra no abatimento`() {
        val conferencia = mock<br.andrew.sap.services.uzzipay.PixAntesDeFaturar>()
        controller.pixAntesDeFaturar = conferencia
        whenever(conferencia.conferir(listOf(7))).thenReturn(mapOf(7 to listOf("654", "655")), emptyMap())
        loteResponde { listOf(BatchResponse(201, null, true)) }

        gerar().let {
            assertEquals(400, it.statusCode.value())
            assertTrue((it.body as Map<*, *>)["mensagem"].toString().startsWith("Pedido 107: o PIX foi pago no banco"), it.body.toString())
            assertTrue((it.body as Map<*, *>)["mensagem"].toString().endsWith("Se continuar, procure o financeiro e informe o adiantamento Nº 654, 655."), it.body.toString())
        }
        verify(lote, org.mockito.kotlin.never()).run(any<BatchList>())
        verify(ordens, org.mockito.kotlin.never()).pixPagosPorPedido(any())

        assertEquals(200, gerar().statusCode.value())
        org.mockito.kotlin.inOrder(conferencia, ordens, lote).apply {
            verify(conferencia, times(2)).conferir(listOf(7))
            verify(ordens).pixPagosPorPedido(listOf(7))
            verify(lote).run(any<BatchList>())
        }
    }

    @Test
    fun `resposta perdida e notas que aparecem depois nao geram um segundo lote`() {
        loteResponde { throw queda }
        val erro = incerto()
        assertEquals(queda, erro.cause)
        controller.envioNaoConfirmado(erro).let {
            assertEquals(409, it.statusCode.value())
            assertEquals("RESULTADO_INCERTO", (it.body as Map<*, *>)["codigo"])
        }
        assertTrue(acoes().single().startsWith("Geração de notas com resultado não confirmado"), acoes().toString())
        incerto()

        noSap(90)
        whenever(ordens.planoDeGeracao(5)).thenReturn(PlanoDeGeracao(emptySet(), emptyList(), emptyList()))
        assertTrue(assertThrows<Exception> { gerar() }.message!!.contains("ja tem notas geradas"))
        assertEquals("Fechada (as notas já existiam)", acoes().last())
        assertNull(trava.envioPendente(5))
        verify(lote).run(any<BatchList>())
    }

    @Test
    fun `resposta perdida e nada gravado libera a geracao depois da espera`() {
        controller.carenciaEnvio = Duration.ofMillis(300)
        loteResponde { throw queda }
        incerto()
        incerto()
        verify(lote).run(any<BatchList>())

        Thread.sleep(350)
        loteResponde { listOf(BatchResponse(201, null, true)) }
        assertEquals(200, gerar().statusCode.value())
        verify(lote, times(2)).run(any<BatchList>())
        assertNull(trava.envioPendente(5))
    }

    @Test
    fun `erro 5xx e resposta ilegivel tambem nao confirmam, e outra ordem nao espera`() {
        listOf(HttpServerErrorException(HttpStatus.BAD_GATEWAY), NullPointerException()).forEach { falha ->
            controller.carenciaEnvio = Duration.ofMillis(1)
            loteResponde { throw falha }
            incerto()
            assertNull(trava.envioPendente(6))
            Thread.sleep(5)
        }
    }

    @Test
    fun `recusa do SAP libera na hora e continua como recusada`() {
        loteResponde { throw BatchRecusadoException("400 - Lote insuficiente") }
        repeat(2) { assertThrows<BatchRecusadoException> { gerar() } }
        assertTrue(acoes().all { it.startsWith("Geração de notas recusada") }, acoes().toString())
        assertNull(trava.envioPendente(5))
        verify(lote, times(2)).run(any<BatchList>())
    }

    @Test
    fun `sem conexao com o SAP nada saiu, e a ordem nao espera`() {
        loteResponde { throw org.springframework.web.client.ResourceAccessException("sem conexao", java.net.ConnectException("recusada")) }
        repeat(2) {
            val erro = assertThrows<br.andrew.sap.services.abstracts.SapIndisponivelException> { gerar() }
            assertEquals(503, controller.semConexaoComSap(erro).statusCode.value())
        }
        assertTrue(acoes().all { it.startsWith("Geração de notas não enviada") }, acoes().toString())
        assertNull(trava.envioPendente(5))
        verify(lote, times(2)).run(any<BatchList>())
    }

    @Test
    fun `entrega faltante sem resposta espera, mesmo com a nota antiga da ordem`() {
        noSap(90)
        val falta = listOf(CarregamentoLinha(U_docEntryFatura = 60, U_baseLine = 0, U_qtdRetirada = 4.0, U_itemCode = "PAC1", U_cardCode = "C1"))
        whenever(ordens.planoDeGeracao(5)).thenReturn(PlanoDeGeracao(emptySet(), emptyList(), emptyList()))
        whenever(ordens.retiradasFaltantes(eq(5), any())).thenReturn(falta)
        whenever(ordens.entregasDaOrdem(any(), any(), any())).thenReturn(listOf(Delivery("C1", null, listOf(), "2") to 1060))
        val lotes = listOf(BatchesGroupByItemCode().also { it.DocEntry = 60; it.BaseType = 13; it.BaseLine = 0; it.ItemCode = "PAC1"
            it.Batches = listOf(BatchStock("L1", "4.0", "500.01")) })
        loteResponde { throw queda }
        incerto { gerar(lotes) }
        assertTrue(acoes().single().startsWith("Geração de entregas com resultado não confirmado"), acoes().toString())
        incerto { gerar(lotes) }
        verify(lote).run(any<BatchList>())
    }

    @Test
    fun `a ordem nao e editada enquanto o envio nao se confirma`() {
        loteResponde { throw queda }
        incerto()
        val dto = CarregamentoDto(OData(linkedMapOf("DocEntry" to 5)).tryGetValue<Carregamento>(), listOf())
        incerto { controller.save(dto, null) }
        verify(lote).run(any<BatchList>())
        assertNotNull(trava.envioPendente(5))
        assertFalse(acoes().any { "Altera" in it })
    }
}
