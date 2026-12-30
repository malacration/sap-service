package br.andrew.sap.schedules

import br.andrew.sap.controllers.integracao.RdStationController
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.telegram.TipoMensagem
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.integracao.TelegramRequestService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.time.Duration
import java.time.Instant

class SendOrderToEventToRdStationTest {

    private var agora = Instant.parse("2026-12-29T12:00:00Z")
    private val recusados = mutableSetOf<Int>()
    private val semRd = mutableSetOf<Int>()
    private var abertos = listOf(pedido(7), pedido(8))

    private fun pedido(id: Int) = OrderSales("C$id", null, listOf(), "2").also { it.docEntry = id; it.docNum = "$id" }

    private val rd = mock<RdStationController> {
        on { getByCodParceiro(any<Document>()) } doAnswer { if (it.getArgument<Document>(0).docEntry in semRd) throw RuntimeException("RD fora") else "ok" }
    }
    private val pedidos = mock<OrdersService> {
        on { getAll(eq(OrderSales::class.java), any<Filter>()) } doAnswer { abertos }
        on { update(any<String>(), any()) } doAnswer { if (it.getArgument<String>(1).toInt() in recusados) throw RuntimeException("(88) recusado") else null }
    }
    private val telegram = mock<TelegramRequestService>()
    private val job = SendOrderToEventToRdStation(rd, pedidos, "CLI9999901", 10, listOf(2), telegram).also { j -> j.agora = { agora } }

    private fun rodar(vezes: Int, intervalo: Duration = Duration.ofSeconds(30)) = repeat(vezes) { job.execute(); agora += intervalo }

    private fun eventos(id: Int, vezes: Int) = verify(rd, times(vezes)).getByCodParceiro(org.mockito.kotlin.argThat<Document> { docEntry == id })

    @Test
    fun `pedido que o SAP recusa marcar envia o evento uma vez e nao segura os outros`() {
        recusados += 7
        job.execute()
        abertos = listOf(pedido(7), pedido(9))
        agora += Duration.ofSeconds(30)
        rodar(120)
        eventos(7, 1)
        eventos(8, 1)
        verify(telegram, times(1)).send(any(), eq(TipoMensagem.erros))
    }

    @Test
    fun `a marca e tentada de novo mais espacada, e quando passa o pedido termina`() {
        abertos = listOf(pedido(7))
        recusados += 7
        // 1 hora de ciclos de 30 s: em 0, 1, 3, 7, 15, 25, 35, 45 e 55 minutos
        rodar(120)
        verify(pedidos, times(9)).update(any<String>(), eq("7"))
        recusados.clear()
        agora += Duration.ofMinutes(10)
        job.execute()
        verify(telegram).send("Pedido - DocNum: 7 - Enviado ao RdStation", TipoMensagem.eventos)
        eventos(7, 1)
    }

    @Test
    fun `evento que nao saiu e tentado de novo ate sair`() {
        semRd += 7
        job.execute()
        eventos(8, 1)
        verify(pedidos, times(0)).update(any<String>(), eq("7"))
        semRd.clear()
        agora += Duration.ofMinutes(1)
        abertos = listOf(pedido(7))
        job.execute()
        eventos(7, 2)
        verify(pedidos).update(any<String>(), eq("7"))
    }

    @Test
    fun `Telegram fora do ar nao interrompe os outros pedidos`() {
        recusados += 7
        org.mockito.kotlin.whenever(telegram.send(any(), any())).thenThrow(RuntimeException("telegram fora"))
        job.execute()
        eventos(8, 1)
        verify(pedidos).update(any<String>(), eq("8"))
    }
}
