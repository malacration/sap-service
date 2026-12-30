package br.andrew.sap.services.logistica

import br.andrew.sap.controllers.logistica.CarregamentoController
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.services.documents.DeliveryService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Linhas, NFs e entregas da ordem lidas pelo sap-odbc (em paralelo) e o GET enxuto do vinculo das notas. */
class CarregamentoLeiturasOdbcTest {

    private val odbc: OdbcClient = mock(OdbcClient::class.java)
    private val service = CarregamentoService(
        mock(br.andrew.sap.services.batch.BatchService::class.java),
        mock(br.andrew.sap.services.documents.OrdersService::class.java),
        mock(br.andrew.sap.services.abstracts.SqlQueriesService::class.java),
        odbc,
        mock(br.andrew.sap.services.fiscal.TaxNfeService::class.java),
        mock(br.andrew.sap.model.sistema.SapEnvrioment::class.java),
        mock(org.springframework.web.client.RestTemplate::class.java),
        mock(br.andrew.sap.services.security.AuthService::class.java),
        CarregamentoUtilizacoes(listOf(9)),
    )

    private val nota = mapOf("Tipo" to 13, "DocEntry" to "500.0", "DocNum" to 1, "U_faturadoOrdemCarregamento" to null,
        "LinhaNota" to 0, "PedidoDocEntry" to 10.0, "PedidoLinha" to "1", "Quantidade" to "5.500000")
    private val entrega = mapOf("Tipo" to 15, "DocEntry" to 600, "U_faturadoOrdemCarregamento" to 7.0, "LinhaNota" to 0,
        "OrdemPedidoDocEntry" to null, "OrdemPedidoLinha" to null, "Quantidade" to 2)
    private val linha = mapOf("DocEntry" to 10, "DocNum" to "1001", "CardCode" to "C1", "CardName" to "Cli", "LineNum" to 1.0,
        "ItemCode" to "I", "WhsCode" to "01", "Quantity" to "5", "LineStatus" to "O", "DocStatus" to "O")

    @Test
    fun `linhas do odbc viram os mesmos objetos que o SQLQueries entregava`() {
        val n = CarregamentoService.notaPedido(nota)
        assertEquals(listOf(500, 10, 1, 13, null), listOf(n.DocEntry, n.PedidoDocEntry, n.PedidoLinha, n.Tipo, n.U_faturadoOrdemCarregamento))
        assertEquals(5.5, n.Quantidade)
        val e = CarregamentoService.linhaEntregaPedido(entrega).comoNotaPedido()
        assertEquals(listOf(600, -1, -1, 15, 0, 7), listOf(e.DocEntry, e.PedidoDocEntry, e.PedidoLinha, e.Tipo, e.NaOrdem, e.U_faturadoOrdemCarregamento))
        val l = CarregamentoService.linhaPedido(linha)
        assertEquals(listOf(10, 1, 1001, "O", "01", "Cli"), listOf(l.DocEntry, l.LineNum, l.DocNum, l.LineStatus, l.WhsCode, l.CardName))
        assertEquals(5.0, l.Quantity)
    }

    @Test
    fun `status do pedido lido no odbc impede planejar a geracao de uma linha ainda aberta`() {
        val aberto = CarregamentoService.linhaPedido(linha)
        val fechado = CarregamentoService.linhaPedido(linha + mapOf("DocEntry" to 11, "DocNum" to 1002, "DocStatus" to "C"))
        val plano = CarregamentoService.planoDeGeracao(7, listOf(aberto, fechado), emptyList())

        assertEquals(setOf(10 to 1), plano.aGerar)
        assertEquals(listOf(10), plano.linhasAGerar.map { it.DocEntry })
        assertEquals(listOf("1002"), plano.bloqueados)
    }

    private fun responder(sql: String) = when {
        sql.contains("\"DLN1\"") -> listOf(entrega)
        sql.contains("\"INV1\"") -> listOf(nota)
        else -> listOf(linha)
    }

    @Test
    fun `as tres leituras rodam ao mesmo tempo, uma consulta cada, com o id da ordem`() {
        val juntas = CountDownLatch(3)
        val sqls = argumentCaptor<String>()
        val params = argumentCaptor<Map<String, Any?>>()
        whenever(odbc.consultar(sqls.capture(), params.capture(), eq(10000))).thenAnswer { inv ->
            juntas.countDown()
            //Em sequencia a primeira esperaria as outras e estouraria o prazo.
            assertTrue(juntas.await(5, TimeUnit.SECONDS), "leituras nao simultaneas")
            QueryResponse(rows = responder(inv.getArgument<String>(0)))
        }
        val (linhas, notas) = service.linhasENotas(7)
        assertEquals(1, linhas.size)
        assertEquals(listOf(13, 15), notas.map { it.Tipo }.sorted())
        verify(odbc, org.mockito.kotlin.times(3)).consultar(any(), any(), any())
        assertTrue(params.allValues.all { it == mapOf("U_ORD_CARREGAMENTO" to "7") })
    }

    @Test
    fun `falha do odbc em uma leitura falha tudo com mensagem clara`() {
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { inv ->
            if (inv.getArgument<String>(0).contains("\"INV1\"")) throw RuntimeException("timeout")
            QueryResponse(rows = responder(inv.getArgument<String>(0)))
        }
        val erro = assertThrows<Exception> { service.linhasENotas(7) }
        assertTrue(erro.message!!.contains("ordem 7") && erro.message!!.contains("sap-odbc") && erro.message!!.contains("timeout"), erro.message)
    }

    @Test
    fun `sincronizar le so o vinculo da nota (GET enxuto), grava com If-Match e nao usa SQLQueries`() {
        val carregamento = mock(CarregamentoService::class.java)
        whenever(carregamento.getById("39")).thenReturn(OData(linkedMapOf("DocEntry" to 39, "U_Status" to "Aberto")))
        whenever(carregamento.linhasENotas(39)).thenReturn(listOf(CarregamentoService.linhaPedido(linha)) to listOf(CarregamentoService.notaPedido(nota)))
        val inv = mock(InvoiceService::class.java)
        val select = "DocEntry,U_faturadoOrdemCarregamento"
        whenever(inv.getByIdComEtag(500, select)).thenReturn(OData(linkedMapOf("DocEntry" to 500, "U_faturadoOrdemCarregamento" to 0)) to "W/\"9\"")
        whenever(inv.updateIfMatch(any(), eq("500"), eq("W/\"9\""))).thenReturn(true)
        val c = CarregamentoController(carregamento, mock(), inv, mock(DeliveryService::class.java), mock(), mock(), mock(), mock(), mock(), mock(), mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() }

        val r = c.sincronizarNotas(39, null)

        assertEquals(200, r.statusCode.value())
        verify(inv).getByIdComEtag(500, select)
        verify(inv).updateIfMatch(eq(mapOf("U_faturadoOrdemCarregamento" to 39)), eq("500"), eq("W/\"9\""))
    }

    @Test
    fun `resultado truncado pelo sap-odbc falha com mensagem clara em vez de ler pela metade`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(linha), truncated = true))
        val erro = assertThrows<Exception> { service.linhasDosPedidos(7) }
        assertTrue(erro.message!!.contains("ordem 7") && erro.message!!.contains("10000"), erro.message)
        assertThrows<Exception> { service.linhasENotas(7) }
        assertThrows<Exception> { service.linhasComDestino(listOf(10)) }
    }

    @Test
    fun `executor das leituras e limitado, CallerRuns e encerra com o contexto`() {
        val campo = CarregamentoService::class.java.getDeclaredField("leituras").also { it.isAccessible = true }
        val pool = campo.get(service) as java.util.concurrent.ThreadPoolExecutor
        assertEquals(3, pool.maximumPoolSize)
        assertEquals(10, pool.queue.remainingCapacity())
        assertTrue(CarregamentoService::class.java.getMethod("encerrarLeituras").isAnnotationPresent(jakarta.annotation.PreDestroy::class.java))
        service.encerrarLeituras()
        assertTrue(pool.isShutdown)
    }

    @Test
    fun `fila cheia roda na thread de quem chamou, depois do shutdown rejeita em vez de descartar`() {
        val pool = CarregamentoService::class.java.getDeclaredField("leituras").also { it.isAccessible = true }
            .get(service) as java.util.concurrent.ThreadPoolExecutor
        var rodou = false
        pool.rejectedExecutionHandler.rejectedExecution({ rodou = true }, pool)
        assertTrue(rodou)
        service.encerrarLeituras()
        assertThrows<java.util.concurrent.RejectedExecutionException> {
            pool.rejectedExecutionHandler.rejectedExecution({ rodou = false }, pool)
        }
        assertTrue(rodou)
        //Pelo caminho real das leituras: nada de future pendurado em join().
        assertThrows<java.util.concurrent.RejectedExecutionException> { service.linhasENotas(7) }
    }

    @Test
    fun `resultado truncado do OdbcClient real chega como mensagem clara`() {
        val servidor = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(0), 0)
        servidor.createContext("/api/v1/query") { t ->
            val b = """{"columns":[],"rows":[],"rowCount":0,"truncated":true,"elapsedMs":1}""".toByteArray()
            t.responseHeaders.add("Content-Type", "application/json")
            t.sendResponseHeaders(200, b.size.toLong())
            t.responseBody.use { it.write(b) }
        }
        servidor.start()
        try {
            val real = OdbcClient(org.springframework.boot.restclient.RestTemplateBuilder(), "http://localhost:${servidor.address.port}", "k", 30)
            val svc = CarregamentoService(mock(br.andrew.sap.services.batch.BatchService::class.java),
                mock(br.andrew.sap.services.documents.OrdersService::class.java),
                mock(br.andrew.sap.services.abstracts.SqlQueriesService::class.java), real,
                mock(br.andrew.sap.services.fiscal.TaxNfeService::class.java), mock(br.andrew.sap.model.sistema.SapEnvrioment::class.java),
                mock(org.springframework.web.client.RestTemplate::class.java), mock(br.andrew.sap.services.security.AuthService::class.java),
                CarregamentoUtilizacoes(listOf(9)))
            val erro = assertThrows<Exception> { svc.linhasENotas(7) }
            assertEquals("resultado_truncado", (erro.cause as br.andrew.sap.services.odbc.OdbcException).codigo)
            assertTrue(erro.message!!.contains("ordem 7") && erro.message!!.contains("Restrinja"), erro.message)
            svc.encerrarLeituras()
        } finally { servidor.stop(0) }
    }

    @Test
    fun `sincronizar-notas devolve erro no campo mensagem, o que o front le`() {
        val carregamento = mock(CarregamentoService::class.java)
        whenever(carregamento.getById("39")).thenThrow(RuntimeException("falha de leitura"))
        val r = CarregamentoController(carregamento, mock(), mock(InvoiceService::class.java), mock(DeliveryService::class.java),
            mock(), mock(), mock(), mock(), mock(), mock(), mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() }.sincronizarNotas(39, null)
        assertEquals(400, r.statusCode.value())
        assertEquals(mapOf("mensagem" to "falha de leitura"), r.body)
    }

    private val selectVinculo = "DocEntry,U_faturadoOrdemCarregamento"

    private fun controllerComNota(inv: InvoiceService, carregamento: CarregamentoService = mock(CarregamentoService::class.java)): CarregamentoController {
        whenever(carregamento.getById("39")).thenReturn(OData(linkedMapOf("DocEntry" to 39, "U_Status" to "Aberto")))
        whenever(carregamento.linhasENotas(39)).thenReturn(listOf(CarregamentoService.linhaPedido(linha)) to listOf(CarregamentoService.notaPedido(nota)))
        return CarregamentoController(carregamento, mock(), inv, mock(DeliveryService::class.java), mock(), mock(), mock(), mock(), mock(), mock(), mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() }
    }

    private fun lido(vinculo: Int) = OData(linkedMapOf("DocEntry" to 500, "U_faturadoOrdemCarregamento" to vinculo))

    @Test
    fun `sem ETag no GET enxuto usa o GET completo, e sem ETag nenhum recusa sem gravar`() {
        val inv = mock(InvoiceService::class.java)
        whenever(inv.getByIdComEtag(500, selectVinculo)).thenReturn(lido(0) to null)
        whenever(inv.getByIdComEtag(500, null)).thenReturn(lido(0) to "W/\"3\"")
        whenever(inv.updateIfMatch(any(), eq("500"), eq("W/\"3\""))).thenReturn(true)
        assertEquals(200, controllerComNota(inv).sincronizarNotas(39, null).statusCode.value())
        verify(inv).updateIfMatch(eq(mapOf("U_faturadoOrdemCarregamento" to 39)), eq("500"), eq("W/\"3\""))

        val semEtag = mock(InvoiceService::class.java)
        whenever(semEtag.getByIdComEtag(500, selectVinculo)).thenReturn(lido(0) to null)
        whenever(semEtag.getByIdComEtag(500, null)).thenReturn(lido(0) to null)
        val r = controllerComNota(semEtag).sincronizarNotas(39, null)
        assertEquals(400, r.statusCode.value())
        verify(semEtag, org.mockito.kotlin.never()).updateIfMatch(any(), any(), any())
    }

    @Test
    fun `falha em uma leitura da ordem aborta antes de qualquer gravacao, mesmo com retiradas`() {
        val carregamento = mock(CarregamentoService::class.java)
        val inv = mock(InvoiceService::class.java)
        val entregas = mock(DeliveryService::class.java)
        whenever(carregamento.getById("39")).thenReturn(OData(linkedMapOf("DocEntry" to 39, "U_Status" to "Aberto",
            "ORD_CRG_LINHACollection" to listOf(linkedMapOf("DocEntry" to 39, "LineId" to 1, "U_baseType" to 13, "U_docEntryFatura" to 100, "U_baseLine" to 0, "U_qtdRetirada" to 2.0)))))
        whenever(carregamento.linhasENotas(39)).thenThrow(RuntimeException("Nao foi possivel ler as notas da ordem 39 no SAP (sap-odbc): timeout"))
        val c = CarregamentoController(carregamento, mock(), inv, entregas, mock(), mock(), mock(), mock(), mock(), mock(), mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() }

        val r = c.sincronizarNotas(39, null)

        assertEquals(400, r.statusCode.value())
        verify(entregas, org.mockito.kotlin.never()).updateIfMatch(any(), any(), any())
        verify(inv, org.mockito.kotlin.never()).updateIfMatch(any(), any(), any())
        verify(carregamento, org.mockito.kotlin.never()).update(any(), any())
    }
}
