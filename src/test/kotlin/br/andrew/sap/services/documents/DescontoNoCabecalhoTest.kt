package br.andrew.sap.services.documents

import br.andrew.sap.controllers.documents.OrderSalesController
import br.andrew.sap.controllers.documents.QuotationsController
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.forca.PedidoVenda
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.Quotation
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.autorizacao.AutorizacaoService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

/** Desconto no cabecalho e recusado na digitacao, nas filiais que calculam o ICMS desonerado, antes de gravar no SAP. */
class DescontoNoCabecalhoTest {
    private val regra = DescontoNoCabecalho(ImpostosDesonerados(listOf(10), listOf(25), listOf(2, 4, 11, 17, 18)))
    private val vendedor = User("7", "Fulano", UserOriginEnum.SalePerson, "f", "", "", listOf(2), listOf("vendedor"))

    private fun documento(filial: String = "2", ajuste: Document.() -> Unit = {}) =
        Quotation("C1", "2026-12-30", listOf(Product("A", "10", "5.00", 9)), filial).apply(ajuste)

    @Test fun `recusa percentual, valor e total menor que a soma, dizendo o que fazer`() {
        val casos = listOf<Document.() -> Unit>({ discountPercent = 5.0 }, { discountPercent = -1.0 }, { totalDiscount = "3.50" }, { totalDiscount = "3,50" }, { DocTotal = "49.00" }, { DocTotal = "49,00" })
        casos.forEachIndexed { i, ajuste ->
            listOf("2", "4", "11", "17", "18").forEach { filial ->
                val erro = assertThrows<SituacaoRecusadaException>("caso $i filial $filial") { regra.recusar(documento(filial, ajuste)) }
                assertTrue(erro.message!!.contains("desconto no cabeçalho") && erro.message!!.contains("em cada produto"), erro.message)
            }
        }
        assertTrue(assertThrows<SituacaoRecusadaException> { regra.recusarNaAprovacao(documento { discountPercent = 5.0 }) }
            .message!!.contains("Rejeite esta autorização"))
    }

    @Test fun `sem desconto no cabecalho, com desconto so no produto ou em outra filial, passa`() {
        assertDoesNotThrow {
            regra.recusar(documento())
            regra.recusar(documento { discountPercent = 0.0; totalDiscount = "0"; DocTotal = "50.00" })
            regra.recusar(documento { totalDiscount = ""; DocTotal = " " })
            regra.recusar(documento { DocumentLines.forEach { it.DiscountPercent = 10.0 } })
            regra.recusar(documento("7") { discountPercent = 5.0 })
        }
    }

    @Test fun `o desconto vem do JSON da rota`() {
        val lido = OData().mapper.readValue("""{"CardCode":"C1","BPL_IDAssignedToInvoice":"2","DiscountPercent":5,
            "DocumentLines":[{"ItemCode":"A","Quantity":"1","UnitPrice":"10"}]}""", Quotation::class.java)
        assertThrows<SituacaoRecusadaException> { regra.recusar(lido) }
    }

    @Test fun `nenhuma rota de digitacao grava documento nem autorizacao com desconto no cabecalho`() {
        val cotacoes = mock<QuotationsService>()
        val pedidos = mock<OrdersService>()
        val autorizacoes = mock<AutorizacaoService>()
        val c = QuotationsController(cotacoes, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), autorizacoes, false)
            .also { it.descontoNoCabecalho = regra }
        val p = OrderSalesController(pedidos, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), autorizacoes, mock(), false, false)
            .also { it.descontoNoCabecalho = regra }
        val pedido = OrderSales("C1", "2026-12-30", listOf(Product("A", "10", "5.00", 9)), "2").also { it.discountPercent = 5.0 }
        val forca = PedidoVenda("C1", "2", "forma", "5_-1", listOf(), "1").also { it.desconto = 5.0 }

        assertThrows<SituacaoRecusadaException> { c.saveForAngular(documento { discountPercent = 5.0 }, vendedor) }
        assertThrows<SituacaoRecusadaException> { p.saveForAngular(pedido, vendedor) }
        assertThrows<SituacaoRecusadaException> { c.save(forca) }
        assertThrows<SituacaoRecusadaException> { p.saveForSovis(forca) }
        verifyNoInteractions(cotacoes, pedidos, autorizacoes)

        // o mesmo pedido da forca de vendas sem desconto segue
        whenever(cotacoes.save(any())).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"C1","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"DocEntry":9}""")))
        c.save(PedidoVenda("C1", "2", "forma", "5_-1", listOf(), "1"))
        verify(cotacoes).save(any())
        assertEquals(0.0, PedidoVenda("C1", "2", "forma", "5_-1", listOf(), "1").desconto)
    }
}
