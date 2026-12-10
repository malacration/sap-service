package br.andrew.sap.controllers.documents

import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.services.*
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.autorizacao.AutorizacaoService
import br.andrew.sap.services.autorizacao.RegraAutorizacaoService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.documents.PedidoTesteService
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.LocalidadeService
import br.andrew.sap.services.logistica.RegiaoService
import br.andrew.sap.services.pricing.ComissaoService
import br.andrew.sap.services.stock.ItemsService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.whenever
import org.springframework.context.ApplicationEventPublisher

class OrderSalesControllerUsageNameTest {

    private fun linha(usage: Int) = OData(linkedMapOf<String, Any?>("CardCode" to "C1", "DocEntry" to usage, "Usage" to usage)).tryGetValue<OrderSales>()

    @Test
    fun `UsageName chega na 1a pagina e nas paginas seguintes, mantendo o nextLink`() {
        val carregamento = mock(CarregamentoService::class.java)
        whenever(carregamento.faturasDaOrdem(any(), org.mockito.kotlin.anyOrNull())).thenReturn(emptyList())
        whenever(carregamento.preencherUsageName(any())).thenAnswer { inv ->
            @Suppress("UNCHECKED_CAST") (inv.arguments[0] as List<OrderSales>).onEach { it.UsageName = "Nome${it.Usage}" }
        }
        val orders = mock(OrdersService::class.java)
        whenever(orders.FindLoadOrders("7")).thenReturn(NextLink(listOf(linha(9)), "p2"))
        val sql = mock(SqlQueriesService::class.java)
        whenever(sql.nextLink("p2")).thenReturn(OData(linkedMapOf("value" to listOf(mapOf("CardCode" to "C1", "DocEntry" to 10, "Usage" to 10)), "odata.nextLink" to "p3")))
        val controller = OrderSalesController(orders, mock(ItemsService::class.java), mock(DownPaymentService::class.java), mock(PedidoTesteService::class.java),
            mock(ComissaoService::class.java), mock(TelegramRequestService::class.java), mock(ApplicationEventPublisher::class.java), sql,
            mock(BusinessPartnersService::class.java), mock(RegiaoService::class.java), mock(LocalidadeService::class.java),
            mock(RegraAutorizacaoService::class.java), mock(AutorizacaoService::class.java), carregamento, false, false)

        val pagina1 = controller.findLoadOrders("7")
        val pagina2 = controller.findAllLoadOrders("p2")

        assertEquals(listOf("Nome9"), pagina1.content.map { it.UsageName })
        assertEquals("p2", pagina1.nextLink)
        assertEquals(listOf("Nome10"), pagina2.content.map { it.UsageName })
        assertEquals("p3", pagina2.nextLink)
    }
}
