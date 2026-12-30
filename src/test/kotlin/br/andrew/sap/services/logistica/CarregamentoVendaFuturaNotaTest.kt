package br.andrew.sap.services.logistica

import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Product
import com.fasterxml.jackson.annotation.JsonInclude
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** NF gerada pela ordem a partir de pedido de contrato de venda futura leva U_venda_futura e U_entrega_vf. */
class CarregamentoVendaFuturaNotaTest {

    private fun pedido(contrato: Int?, entregaVf: Int) = OrderSales("C1", "2026-12-01",
        listOf(Product("I", "1", "1").also { it.DocEntry = 7; it.LineNum = 0 }), "1").also {
        it.docObjectCode = DocumentTypes.oOrders; it.U_venda_futura = contrato; it.U_entrega_vf = entregaVf }

    private fun nota(p: OrderSales) = OrderSales(p.CardCode, p.DocDueDate, p.DocumentLines, "1").also {
        it.docObjectCode = p.docObjectCode }.toDocument(DocumentTypes.oInvoices, 1)

    private fun json(n: OrderSales) = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().rebuild().changeDefaultPropertyInclusion { it.withValueInclusion(JsonInclude.Include.NON_NULL) }.build().writeValueAsString(n)

    @Test
    fun `pedido de contrato leva os campos de venda futura para a NF`() {
        val p = pedido(55, 1)
        val n = nota(p)
        CarregamentoService.copiarVendaFutura(p, n)
        assertEquals(55, n.U_venda_futura)
        assertEquals(1, n.U_entrega_vf)
        assertTrue(json(n).contains("\"U_venda_futura\":55") && json(n).contains("\"U_entrega_vf\":1"), json(n))
    }

    @Test
    fun `U_entrega_vf do pedido nunca e sobrescrito por 0, mesmo sem U_venda_futura no pedido`() {
        val p = pedido(null, 1)
        val n = nota(p)
        CarregamentoService.copiarVendaFutura(p, n)
        assertEquals(1, n.U_entrega_vf)
        assertEquals(null, n.U_venda_futura)
    }

    @Test
    fun `pedido normal nao leva campo de venda futura`() {
        for (p in listOf(pedido(null, 0), pedido(0, 0))) {
            val n = nota(p)
            CarregamentoService.copiarVendaFutura(p, n)
            assertEquals(null, n.U_venda_futura)
            assertEquals(0, n.U_entrega_vf)
            assertFalse(json(n).contains("\"U_venda_futura\""), json(n))
        }
    }

    private fun pedidoBase(docEntry: Int, contrato: Int?, entregaVf: Int) = OrderSales("C1", "2026-12-01",
        listOf(Product("I", "1", "1").also { it.DocEntry = docEntry; it.LineNum = 0; it.LineStatus = "bost_Open"; it.U_ORD_CARREGAMENTO = 5 }), "1").also {
        it.DocEntry = docEntry.toString(); it.docNum = "9$docEntry"; it.docObjectCode = DocumentTypes.oOrders
        it.DocumentStatus = DocumentStatus.bost_Open
        it.U_venda_futura = contrato; it.U_entrega_vf = entregaVf }

    /** Gera as notas da ordem 5 pelo endpoint e devolve os corpos das NFs (POST) que iriam no lote ao SAP. */
    private fun notasGeradas(vararg pedidos: OrderSales): List<br.andrew.sap.model.sap.documents.base.Document> {
        val servico = org.mockito.kotlin.mock<CarregamentoService>()
        val pedidosSvc = org.mockito.kotlin.mock<br.andrew.sap.services.documents.OrdersService>()
        val batch = org.mockito.kotlin.mock<br.andrew.sap.services.batch.BatchService>()
        val inv = org.mockito.kotlin.mock<br.andrew.sap.services.documents.InvoiceService>()
        val ent = org.mockito.kotlin.mock<br.andrew.sap.services.documents.DeliveryService>()
        org.mockito.kotlin.whenever(inv.getAll(org.mockito.kotlin.eq(br.andrew.sap.model.sap.documents.base.Document::class.java), org.mockito.kotlin.any<br.andrew.sap.infrastructure.odata.Filter>())).thenReturn(listOf())
        org.mockito.kotlin.whenever(ent.getAll(org.mockito.kotlin.eq(br.andrew.sap.model.sap.documents.base.Document::class.java), org.mockito.kotlin.any<br.andrew.sap.infrastructure.odata.Filter>())).thenReturn(listOf())
        org.mockito.kotlin.whenever(servico.getById("5")).thenReturn(br.andrew.sap.infrastructure.odata.OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")))
        org.mockito.kotlin.whenever(servico.planoDeGeracao(5)).thenReturn(PlanoDeGeracao(pedidos.map { it.DocEntry!!.toInt() to 0 }.toSet(), listOf(), listOf()))
        org.mockito.kotlin.whenever(servico.procuraSequenceCode(org.mockito.kotlin.any())).thenReturn(listOf(br.andrew.sap.model.sap.sistema.SequenceCode(1)))
        org.mockito.kotlin.whenever(pedidosSvc.getAll(org.mockito.kotlin.eq(OrderSales::class.java), org.mockito.kotlin.any<br.andrew.sap.infrastructure.odata.Filter>())).thenReturn(pedidos.toList())
        val lote = org.mockito.kotlin.argumentCaptor<br.andrew.sap.services.batch.BatchList>()
        org.mockito.kotlin.whenever(batch.run(lote.capture())).thenReturn(listOf())
        val c = br.andrew.sap.controllers.logistica.CarregamentoController(servico, org.mockito.kotlin.mock(), inv, ent, pedidosSvc, batch,
            org.mockito.kotlin.mock(), org.mockito.kotlin.mock(), org.mockito.kotlin.mock(), org.mockito.kotlin.mock(), org.mockito.kotlin.mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() }
        //O que acontece depois do lote (fechar ordem/pedidos) nao interessa aqui; o corpo das NFs ja foi enviado ao batch.
        runCatching { c.saveForAngular(5, listOf(), null) }
        return lote.firstValue.filter { it.method == br.andrew.sap.services.batch.BatchMethod.POST }
            .map { it.payload as br.andrew.sap.model.sap.documents.base.Document }
    }

    @Test
    fun `geracao de notas pelo endpoint envia os campos de venda futura so para pedido de contrato`() {
        val notas = notasGeradas(pedidoBase(7, 55, 1), pedidoBase(8, null, 0))
        assertEquals(2, notas.size)
        val vf = json(notas[0] as OrderSales); val normal = json(notas[1] as OrderSales)
        assertTrue(vf.contains("\"U_venda_futura\":55") && vf.contains("\"U_entrega_vf\":1"), vf)
        assertTrue(normal.contains("\"U_entrega_vf\":0") && !normal.contains("\"U_venda_futura\""), normal)
    }
}
