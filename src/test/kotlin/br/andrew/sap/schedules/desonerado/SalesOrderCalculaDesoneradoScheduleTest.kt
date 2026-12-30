package br.andrew.sap.schedules.desonerado

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.OrderBy
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.documents.CalculoDesoneradoPedido
import br.andrew.sap.services.documents.CalculoRecusadoException
import br.andrew.sap.services.documents.DescontoNoCabecalhoException
import br.andrew.sap.schedules.DraftCalculaDesoneradoSchedule
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.documents.OrigemDesonerado
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.financeiro.DraftsService
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doCallRealMethod
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.same
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class SalesOrderCalculaDesoneradoScheduleTest {
    private val calculados = mutableListOf<Int?>()
    private val calculo = mock<CalculoDesoneradoPedido>()
    private val pedidos = mock<OrdersService>()
    private val job = SalesOrderCalculaDesoneradoSchedule(calculo, pedidos, ImpostosDesonerados(listOf(10), listOf(), listOf(2, 11)))
    private val log = LoggerFactory.getLogger(SalesOrderCalculaDesoneradoSchedule::class.java) as Logger
    private val avisos = ListAppender<ILoggingEvent>().also { it.start(); log.addAppender(it) }

    @AfterEach
    fun soltarLog() { log.detachAppender(avisos) }

    /** No formato do Service Layer. */
    private fun pagina(vararg docEntry: Int) = OData(linkedMapOf("value" to docEntry.map { mutableMapOf("DocEntry" to it, "DocNum" to 90 + it,
        "CardCode" to "C1", "DocDueDate" to "2026-12-28", "BPL_IDAssignedToInvoice" to 11,
        "DocumentLines" to listOf(mapOf("ItemCode" to "I", "Quantity" to 1.0, "UnitPrice" to 1.0))) }))

    /** So get, next e o corpo real de getAllNextBy: o servico de verdade precisaria do SAP. */
    private fun noSap(primeira: OData, vararg seguintes: OData) = noSap(pedidos, primeira, *seguintes)

    private fun noSap(pedidos: EntitiesService<*>, primeira: OData, vararg seguintes: OData) {
        val fila = seguintes.toMutableList()
        whenever(pedidos.get(any(), any(), any())).thenReturn(primeira)
        doAnswer { fila.removeAt(0) }.whenever(pedidos).next(any<OData>())
        doCallRealMethod().whenever(pedidos).getAllNextBy(any(), any<Class<Document>>())
    }

    private fun falhar(vararg falhas: Pair<Int, Throwable>) = doAnswer {
        val pedido = it.getArgument<Document>(0).docEntry
        falhas.toMap()[pedido]?.let { e -> throw e }
        calculados += pedido
        true
    }.whenever(calculo).calcular(any())

    @Test
    fun `desconto no cabecalho avisa na primeira vez e de hora em hora, sem parar os outros pedidos`() {
        noSap(pagina(1, 2))
        falhar(1 to DescontoNoCabecalhoException("O Pedido 91"))
        val inicio = Instant.parse("2026-12-29T12:00:00Z")
        fun rodar(segundos: Long) { job.lote.clock = Clock.fixed(inicio.plusSeconds(segundos), ZoneOffset.UTC); job.execute() }

        rodar(0); rodar(15); rodar(3599)
        assertEquals(1, avisos.list.size)
        rodar(3600)
        assertEquals(2, avisos.list.size)
        assertEquals(listOf(2, 2, 2, 2), calculados)
    }

    @Test
    fun `le todas as paginas em ordem fixa e um pedido que falha nao para os outros`() {
        val seguinte = "Orders?\$skip=20"
        noSap(pagina(1, 2).also { it["odata.nextLink"] = seguinte }, pagina(3).also { it["odata.nextLink"] = seguinte }, pagina(4, 5))
        falhar(1 to RuntimeException("SAP recusou"), 4 to RuntimeException("SAP recusou"))

        job.execute()

        assertEquals(listOf(2, 3, 5), calculados)
        val ordem = argumentCaptor<OrderBy>()
        verify(pedidos).get(any(), ordem.capture(), any())
        assertEquals("\$orderby=DocEntry asc", ordem.firstValue.toString())
    }

    @Test
    fun `cotacao e rascunho com desconto nao param os outros`() {
        val impostos = ImpostosDesonerados(listOf(10), listOf(), listOf(2, 11))
        val cotacoes = mock<QuotationsService>().also { noSap(it, pagina(1, 2)) }
        val rascunhos = mock<DraftsService>().also { noSap(it, pagina(1, 2)) }
        doAnswer {
            val n = it.getArgument<Document>(0).docEntry
            if (n == 1) throw DescontoNoCabecalhoException("${it.getArgument<OrigemDesonerado>(1).rotulo} 91")
            calculados += n
            true
        }.whenever(calculo).calcular(any(), any(), any())

        QuotationCalculaDesoneradoSchedule(calculo, cotacoes, impostos).execute()
        DraftCalculaDesoneradoSchedule(10, calculo, rascunhos, mock(), impostos).execute()

        assertEquals(listOf(2, 2), calculados)
        verify(calculo).calcular(argThat { docEntry == 2 }, eq(OrigemDesonerado.COTACAO), same(cotacoes))
        verify(calculo).calcular(argThat { docEntry == 2 }, eq(OrigemDesonerado.RASCUNHO), same(rascunhos))
    }

    private val inicio = Instant.parse("2026-12-29T12:00:00Z")
    private fun rodar(segundos: Long) { job.lote.clock = Clock.fixed(inicio.plusSeconds(segundos), ZoneOffset.UTC); job.execute() }
    private fun naLista(versao: String) = noSap(pagina(1).also { p -> (p["value"] as List<*>).forEach {
        @Suppress("UNCHECKED_CAST") (it as MutableMap<String, Any?>)["odata.etag"] = versao } })
    private var tentativas = 0
    private fun responder(resposta: () -> Boolean) = doAnswer { tentativas++; resposta() }.whenever(calculo).calcular(any())
    private fun recusa(motivo: String) = CalculoRecusadoException("O Pedido 91", mock(), motivo, RuntimeException())

    @Test
    fun `recusa do SAP espera 1, 2, 4 ate 15 minutos e avisa uma vez por motivo`() {
        naLista("v1")
        responder { throw recusa("(17) titulo vencido") }
        val minutos = (0L..75 * 4).filter { val antes = tentativas; rodar(it * 15); tentativas > antes }.map { it / 4 }
        assertEquals(listOf<Long>(0, 1, 3, 7, 15, 30, 45, 60, 75), minutos)
        assertEquals(1, avisos.list.size)
        assertEquals(null, avisos.list.single().throwableProxy)

        responder { throw recusa("(7) Item bloqueado") }
        rodar(90 * 60)
        assertEquals(2, avisos.list.size)
    }

    @Test
    fun `pedido gravado de novo e tentado na hora e recomeca de 1 minuto, e o que saiu da lista e esquecido`() {
        naLista("v1")
        responder { throw recusa("x") }
        rodar(0); rodar(60); rodar(75)
        assertEquals(2, tentativas)
        naLista("v2"); rodar(90)
        assertEquals(3, tentativas)
        rodar(105); rodar(149)
        assertEquals(3, tentativas)
        rodar(150)
        assertEquals(4, tentativas)
        assertEquals(1, avisos.list.size)
        noSap(pagina()); rodar(165)
        naLista("v2"); rodar(180)
        assertEquals(5, tentativas)
    }

    @Test
    fun `falha de conexao nao espera, e desconto recusado pelo SAP espera`() {
        naLista("v1")
        responder { throw org.springframework.web.client.ResourceAccessException("timeout") }
        listOf(0L, 15, 30).forEach(::rodar)
        assertEquals(3, tentativas)
        responder { throw DescontoNoCabecalhoException("O Pedido 91", RuntimeException(), "Desconto nao permitido") }
        listOf(45L, 60, 104).forEach(::rodar)
        assertEquals(4, tentativas)
    }

    @Test
    fun `pedido que muda no meio varias vezes seguidas deixa um aviso`() {
        naLista("v1")
        responder { false }
        (0L..2).forEach { rodar(it * 15) }
        assertEquals(0, avisos.list.size)
        (3L..100).forEach { rodar(it * 15) }
        assertEquals(1, avisos.list.size)
    }
}
