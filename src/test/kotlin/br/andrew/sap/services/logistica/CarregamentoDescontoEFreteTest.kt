package br.andrew.sap.services.logistica

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import br.andrew.sap.controllers.documents.OrderSalesController
import br.andrew.sap.controllers.logistica.CarregamentoController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.logistica.Carregamento
import br.andrew.sap.model.logistica.CarregamentoDto
import br.andrew.sap.model.logistica.PedidoUpdate
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DeliveryService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.spy
import org.slf4j.LoggerFactory
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** Pedido com desconto no cabecalho e frete nao entra em ordem de carregamento: a alteracao que o vincula mudaria o total dele no SAP. */
class CarregamentoDescontoEFreteTest {

    private val linhas = ListAppender<ILoggingEvent>()
    private val log = LoggerFactory.getLogger(CarregamentoService::class.java) as Logger

    @BeforeEach
    fun ligarLog() { linhas.start(); log.addAppender(linhas) }

    @AfterEach
    fun desligarLog() { log.detachAppender(linhas) }

    /** Ordem e pedido de cada aviso de total que muda na saida. */
    private val avisos get() = linhas.list.map { it.formattedMessage }.filter { "o SAP deve mudar o total" in it }.map { it.substringBefore(" tem desconto") }

    /** Como o Service Layer responde: valores numericos. O pedido 7 tem desconto e frete; o 8 so frete. */
    private fun dados(id: Int, desconto: String = if (id == 7) "46.2" else "0.0", frete: String = "30.0", linhas: String = "bost_Open", situacao: String = "bost_Open", ordem: Int? = null, quantidade: String = "2") = """
        {"DocEntry":$id,"DocNum":${id + 90},"CardCode":"C1","DocumentStatus":"$situacao","Cancelled":"tNO","BPL_IDAssignedToInvoice":2,"DocTotal":549.1,
         "TotalDiscount":$desconto,"DiscountPercent":6.3094,"DocumentAdditionalExpenses":[{"ExpenseCode":1,"LineNum":0,"LineTotal":$frete}],
         "DocumentLines":[{"ItemCode":"A","LineNum":0,"DocEntry":$id,"Quantity":$quantidade,"LineTotal":702.24,"LineStatus":"$linhas","U_ORD_CARREGAMENTO":$ordem}]}"""

    private fun odata(json: String) = JacksonMappers.plain().readValue(json, OData::class.java)
    private fun recusado(json: String, destino: Set<Pair<Int, Int>> = emptySet()) =
        CarregamentoService.comDescontoEFrete(listOf(odata(json).tryGetValue<OrderSales>()), destino).isNotEmpty()

    @Test
    fun `recusa so com frete e desconto acima da folga, para mais ou para menos`() {
        listOf("46.2", "0.11", "-0.11").forEach { assertTrue(recusado(dados(7, it)), it) }
        listOf("0.0", "0.02", "0.10", "-0.10").forEach { assertEquals(false, recusado(dados(7, it)), it) }
        assertEquals(false, recusado(dados(7, frete = "0.0")))
        assertTrue(recusado(dados(7, frete = "-30.0")))
    }

    /** Pedidos de producao de 2026, uma linha cada: o desconto e so o arredondamento do calculo do ICMS desonerado. */
    @Test
    fun `o resto do calculo do desonerado cresce com a quantidade e nao recusa`() {
        listOf("0.23" to "11080", "0.37" to "23750", "0.75" to "47890", "1.17" to "47520").forEach { (desconto, quantidade) ->
            assertEquals(false, recusado(dados(7, desconto, quantidade = quantidade)), desconto)
        }
        // folga de 47.520 unidades: 0,05 + 0,02 + 4,752
        assertEquals(false, recusado(dados(7, "4.82", quantidade = "47520")))
        assertTrue(recusado(dados(7, "4.83", quantidade = "47520")))
    }

    @Test
    fun `desconto que nao da para ler recusa, com o texto proprio`() {
        listOf("null", "\"\"", "\"3,50\"").forEach { desconto ->
            assertTrue(recusado(dados(7, desconto)), desconto)
            assertEquals(false, recusado(dados(7, desconto, frete = "0.0")), desconto)
        }
        val cena = cena(desconto8 = "null")
        assertEquals("Não foi possível conferir no SAP o desconto do Pedido 98, e o total dele poderia mudar ao entrar na ordem de carregamento. " +
            "Nada foi gravado. Tente de novo; se continuar, procure a Tecnologia.", (cena.salvar(null, 8).body as Map<*, *>)["mensagem"])
        verify(cena.servico, never()).save(any())
    }

    @Test
    fun `pedido que o vinculo nao alteraria nao e recusado`() {
        assertEquals(false, recusado(dados(7, situacao = "bost_Close")))
        assertEquals(false, recusado(dados(7, linhas = "bost_Close")))
        assertEquals(false, recusado(dados(7), destino = setOf(7 to 0)))
    }

    private class Cena(val controller: CarregamentoController, val servico: CarregamentoService, val batch: BatchService, val pedidos: OrdersService)

    /** Ordem 5 aberta com os pedidos [naOrdem]. */
    private fun cena(vararg naOrdem: Int, desconto8: String = "0.0"): Cena {
        val servico = mock<CarregamentoService> {
            on { getById("5") } doReturn OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto"))
            on { save(any()) } doReturn OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto"))
            on { linhasComDestino(any()) } doReturn emptySet()
            on { docEntryPedido(5) } doReturn naOrdem.map(::DocEntry)
        }
        val pedidos = mock<OrdersService> {
            on { getById("7") } doReturn odata(dados(7, ordem = if (7 in naOrdem) 5 else null))
            on { getById("8") } doReturn odata(dados(8, desconto8, ordem = if (8 in naOrdem) 5 else null))
        }
        val notas = mock<InvoiceService> { on { getAll(eq(Document::class.java), any<Filter>()) } doReturn listOf() }
        val entregas = mock<DeliveryService> { on { getAll(eq(Document::class.java), any<Filter>()) } doReturn listOf() }
        val batch = mock<BatchService> { on { run(any<BatchList>()) } doReturn listOf() }
        val c = CarregamentoController(servico, mock(), notas, entregas, pedidos, batch, mock(), mock(), mock(), mock(), mock(), true)
        c.travaCarregamento = travaLocal()
        return Cena(c, servico, batch, pedidos)
    }

    private fun Cena.salvar(ordem: Int?, vararg pedidos: Int) = controller.save(CarregamentoDto(Carregamento(ordem, "x", "Aberto", U_filial = 2,
        U_placa = "ABC1D23", U_motorista = null, U_capacidadeCaminhao = null, U_transportadora = null), pedidos.toList(), listOf(), null), null)

    private fun Cena.alterados(): List<String> = argumentCaptor<BatchList>().let { c ->
        verify(batch).run(c.capture())
        c.firstValue.map { (it.payload as PedidoUpdate).getId() }
    }

    @Test
    fun `criar e editar recusam tudo antes da primeira gravacao, dizendo o pedido`() {
        listOf(null, 5).forEach { ordem ->
            val cena = cena()
            val r = cena.salvar(ordem, 7, 8)
            assertEquals(400, r.statusCode.value())
            assertEquals("O Pedido 97 tem desconto no cabeçalho e frete, e o total dele mudaria ao entrar na ordem de carregamento. Nada foi gravado. " +
                "Retire este pedido da ordem e fature-o diretamente no SAP, conferindo o total.",
                (r.body as Map<*, *>)["mensagem"])
            verify(cena.servico, never()).save(any())
            verify(cena.servico, never()).update(any(), any())
            verify(cena.batch, never()).run(any<BatchList>())
        }
    }

    /**
     * Em HOMOLOG, 463,50 -> 387,08 na primeira ordem; nota cancelada e ordem nova -> 201,41. O pedido reabre com as linhas abertas, sem
     * documento de destino, ainda com o numero da ordem fechada, e com o desconto ja aumentado.
     */
    @Test
    fun `pedido que reabriu porque a nota foi cancelada tambem nao entra em ordem nova`() {
        val cena = cena()
        val reaberto = odata(dados(7, desconto = "208.22", ordem = 4))
        whenever(cena.pedidos.getById("7")).thenReturn(reaberto)
        val r = cena.salvar(null, 7)
        assertEquals(400, r.statusCode.value())
        assertTrue((r.body as Map<*, *>)["mensagem"].toString().startsWith("O Pedido 97 tem desconto no cabeçalho e frete"))
        verify(cena.servico, never()).save(any())
        verify(cena.batch, never()).run(any<BatchList>())
    }

    @Test
    fun `mais de um pedido sai na mesma mensagem, e centavos nao recusam`() {
        val texto = (cena(desconto8 = "3.0").salvar(null, 7, 8).body as Map<*, *>)["mensagem"].toString()
        assertTrue(texto.startsWith("Os Pedidos 97, 98 têm desconto no cabeçalho e frete"), texto)
        val cena = cena(desconto8 = "0.1")
        assertEquals(200, cena.salvar(null, 8).statusCode.value())
        assertEquals(listOf("8"), cena.alterados())
    }

    @Test
    fun `com o pedido ja na ordem, incluir outro nao o altera, e retira-lo continua valendo`() {
        val incluir = cena(7)
        assertEquals(200, incluir.salvar(5, 7, 8).statusCode.value())
        assertEquals(listOf("8"), incluir.alterados())
        val retirar = cena(7, 8)
        assertEquals(200, retirar.salvar(5, 8).statusCode.value())
        assertEquals(listOf("7"), retirar.alterados())
        assertEquals(listOf("Carregamento 5 - Pedido 97"), avisos)
    }

    @Test
    fun `cancelar a ordem que ja tem o pedido continua valendo`() {
        val batch = mock<BatchService>()
        val pedidos = mock<OrdersService> { on { getById("7") } doReturn odata(dados(7, ordem = 5)) }
        val s = spy(CarregamentoService(batch, pedidos, mock(), mock(), mock(), mock(), mock(), mock(), CarregamentoUtilizacoes(listOf(9))))
        doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")) to "e").`when`(s).getByIdComEtag(5)
        doReturn(listOf(DocEntry(7))).`when`(s).docEntryPedido(5)
        doReturn(emptySet<Pair<Int, Int>>()).`when`(s).linhasComDestino(any())
        doReturn(true).`when`(s).updateIfMatch(any(), any(), anyOrNull())
        assertEquals("Cancelado", s.cancelar("5", "u", listOf()).U_Status)
        verify(batch).run(any<BatchList>())
        assertEquals(listOf("Carregamento 5 - Pedido 97"), avisos)
    }

    @Test
    fun `vincular um pedido so, fora da tela, tem a mesma recusa`() {
        val pedidos = mock<OrdersService> {
            on { getById(7) } doReturn odata(dados(7))
            on { getById(8) } doReturn odata(dados(8))
        }
        val servico = mock<CarregamentoService> { on { linhasComDestino(any()) } doReturn emptySet() }
        val c = OrderSalesController(pedidos, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), servico, false, false)
        assertTrue(assertThrows<SituacaoRecusadaException> { c.devolver(7, 5) }.message!!.startsWith("O Pedido 97 tem desconto no cabeçalho e frete"))
        verify(pedidos, never()).update(any(), any())
        c.devolver(8, 5)
        verify(pedidos).update(any(), eq("8"))
    }
}
