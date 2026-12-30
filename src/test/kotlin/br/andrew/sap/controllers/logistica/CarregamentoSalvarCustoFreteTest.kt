package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.logistica.Carregamento
import br.andrew.sap.model.logistica.CarregamentoDto
import br.andrew.sap.model.logistica.RetiradaFatura
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.documents.DeliveryService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.logistica.CarregamentoService
import com.fasterxml.jackson.annotation.JsonInclude
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** Salvar o formulario de uma ordem existente nao pode apagar nem trocar o U_custoFrete do SAP. */
class CarregamentoSalvarCustoFreteTest {

    private val retiradaNoSap = linkedMapOf<String, Any?>("DocEntry" to 5, "LineId" to 1, "U_baseType" to 13,
        "U_docEntryFatura" to 100, "U_baseLine" to 0, "U_qtdRetirada" to 2.0)

    private fun controller(comRetiradas: Boolean, batch: br.andrew.sap.services.batch.BatchService = mock()): Pair<CarregamentoController, CarregamentoService> {
        val servico = mock<CarregamentoService>()
        val noSap = linkedMapOf<String, Any?>("DocEntry" to 5, "U_Status" to "Aberto", "U_custoFrete" to 123.45)
        if (comRetiradas) noSap["ORD_CRG_LINHACollection"] = listOf(retiradaNoSap)
        whenever(servico.getById("5")).thenReturn(OData(noSap))
        val inv = mock<InvoiceService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        val ent = mock<DeliveryService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        return CarregamentoController(servico, mock(), inv, ent, mock(), batch, mock(), mock(), mock(), mock(), mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() } to servico
    }

    private fun dto(custoDoForm: Double?, retiradas: List<RetiradaFatura>?) = CarregamentoDto(
        Carregamento(5, "x", "Aberto", U_filial = 2, U_placa = "ABC1D23", U_motorista = null, U_capacidadeCaminhao = null, U_transportadora = null)
            .also { if (custoDoForm != null) it.U_custoFrete = custoDoForm },
        listOf(), listOf(), retiradas)

    @Test
    fun `edicao reenvia o custo que esta no SAP e descarta o do formulario`() {
        for (doForm in listOf(null, 999.0)) {
            val (c, s) = controller(comRetiradas = false)
            c.save(dto(doForm, listOf()), null)
            val enviados = argumentCaptor<Any>().also { verify(s, org.mockito.kotlin.atLeastOnce()).update(it.capture(), eq("5")) }
                .allValues.filterIsInstance<Carregamento>()
            assertEquals(1, enviados.size)
            assertEquals(123.45, enviados[0].U_custoFrete)
            val json = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().rebuild().changeDefaultPropertyInclusion { it.withValueInclusion(JsonInclude.Include.NON_NULL) }.build().writeValueAsString(enviados[0])
            assertEquals(true, json.contains("\"U_custoFrete\":123.45"), json)
        }
    }

    @Test
    fun `formulario aberto antes do cancelamento ou fechamento nao salva nem reabre a ordem`() {
        val usuario = br.andrew.sap.model.authentication.User("1", "", br.andrew.sap.model.authentication.UserOriginEnum.EmployeesInfo, "", bussinesPlace = emptyList())
        for (depois in listOf("Cancelado", "Fechado")) {
            val batch = mock<br.andrew.sap.services.batch.BatchService>()
            val (c, s) = controller(comRetiradas = true, batch)
            var noSap = "Aberto"
            whenever(s.getById("5")).thenAnswer { OData(linkedMapOf("DocEntry" to 5, "U_Status" to noSap)) }
            whenever(s.cancelar(eq("5"), any(), any(), any())).thenAnswer { noSap = "Cancelado"; dto(null, null).ordemCarregamento }
            val aberto = CarregamentoDto(dto(null, null).ordemCarregamento, listOf(7), listOf(), listOf(RetiradaFatura(100, 0, 1.0)))

            if (depois == "Cancelado") assertEquals(200, c.cancel("5", usuario).statusCode.value()) else noSap = depois
            val r = c.save(aberto, usuario)

            assertEquals(400, r.statusCode.value())
            assertEquals(true, depois in r.body.toString() && "Recarregue" in r.body.toString(), r.body.toString())
            verify(s, never()).update(any(), any())
            verify(s, never()).gravarRetiradas(any(), any())
            org.mockito.kotlin.verifyNoInteractions(batch)
            assertEquals(depois, noSap)
        }
    }

    @Test
    fun `edicao nunca envia o status do formulario, e responde com o do SAP`() {
        val (c, s) = controller(comRetiradas = false)
        val enviados = mutableListOf<String>()
        val json = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()
        // no envio, nao depois: o mesmo objeto volta para a tela com o status
        whenever(s.update(any(), eq("5"))).thenAnswer { enviados += json.writeValueAsString(it.getArgument<Any>(0)); null }
        val form = dto(null, listOf()).also { it.ordemCarregamento.U_Status = "Fechado" }
        val r = c.save(form, null)
        assertEquals(true, enviados.isNotEmpty() && enviados.none { "U_Status" in it }, enviados.toString())
        assertEquals("Aberto", (r.body as Carregamento).U_Status)
    }

    @Test
    fun `sem retirada antes nem depois nao faz o PATCH que substitui colecoes`() {
        val (c, s) = controller(comRetiradas = false)
        c.save(dto(null, listOf()), null)
        verify(s, never()).gravarRetiradas(any(), any())
    }

    @Test
    fun `com retirada antes ou nova ainda grava as retiradas`() {
        val (c1, s1) = controller(comRetiradas = true)
        c1.save(dto(null, listOf()), null)
        verify(s1).prepararRetiradas(eq(5), eq(listOf()))
        verify(s1).gravarRetiradas(eq(5), any())

        val (c2, s2) = controller(comRetiradas = false)
        val nova = RetiradaFatura(100, 0, 1.0)
        c2.save(dto(null, listOf(nova)), null)
        verify(s2).prepararRetiradas(eq(5), eq(listOf(nova)))
        verify(s2).gravarRetiradas(eq(5), any())
    }

    @Test
    fun `falha antes de gravar retiradas nao as restaura, falha ao grava-las restaura as anteriores`() {
        val (c1, s1) = controller(comRetiradas = false)
        whenever(s1.docEntryPedido(5)).thenThrow(RuntimeException("falha no vinculo"))
        org.junit.jupiter.api.assertThrows<RuntimeException> { c1.save(dto(null, listOf()), null) }
        verify(s1, never()).gravarRetiradas(any(), any())

        val (c2, s2) = controller(comRetiradas = true)
        val nova = RetiradaFatura(100, 0, 1.0)
        whenever(s2.gravarRetiradas(eq(5), any())).thenThrow(RuntimeException("saldo"))
        org.junit.jupiter.api.assertThrows<RuntimeException> { c2.save(dto(null, listOf(nova)), null) }
        verify(s2).salvarRetiradas(eq(5), eq(listOf(RetiradaFatura(100, 0, 2.0))))
    }

    @Test
    fun `consulta de linhas com destino falha, o salvar para e nada vai em lote`() {
        val batch = mock<br.andrew.sap.services.batch.BatchService>()
        val servico = mock<CarregamentoService>()
        whenever(servico.getById("5")).thenReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")))
        whenever(servico.linhasComDestino(eq(listOf(7)))).thenThrow(RuntimeException("sap-odbc indisponivel"))
        val inv = mock<InvoiceService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        val ent = mock<DeliveryService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        val c = CarregamentoController(servico, mock(), inv, ent, mock(), batch, mock(), mock(), mock(), mock(), mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() }
        val d = dto(null, null).let { CarregamentoDto(it.ordemCarregamento, listOf(7), listOf(), null) }
        val erro = org.junit.jupiter.api.assertThrows<RuntimeException> { c.save(d, null) }
        assertEquals("sap-odbc indisponivel", erro.message)
        verify(batch, never()).run(any<br.andrew.sap.services.batch.BatchList>())
    }

    @Test
    fun `retirar pedido com linha ja faturada recusa com 400 antes de qualquer gravacao`() {
        val batch = mock<br.andrew.sap.services.batch.BatchService>()
        val pedidos = mock<br.andrew.sap.services.documents.OrdersService>()
        val servico = mock<CarregamentoService>()
        whenever(servico.getById("5")).thenReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")))
        whenever(servico.docEntryPedido(5)).thenReturn(listOf(br.andrew.sap.model.sap.comercial.DocEntry(7)))
        whenever(servico.linhasComDestino(eq(listOf(7)))).thenReturn(setOf(7 to 0))
        whenever(pedidos.getById("7")).thenReturn(OData(linkedMapOf("DocEntry" to 7, "DocNum" to 80563, "CardCode" to "C1", "DocDueDate" to "2026-12-01",
            "DocumentLines" to listOf(linkedMapOf("DocEntry" to 7, "LineNum" to 0, "ItemCode" to "I", "Quantity" to "1", "UnitPrice" to "1",
                "LineStatus" to "bost_Open", "U_ORD_CARREGAMENTO" to 5)))))
        val inv = mock<InvoiceService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        val ent = mock<DeliveryService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        val c = CarregamentoController(servico, mock(), inv, ent, pedidos, batch, mock(), mock(), mock(), mock(), mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() }

        val r = c.save(dto(null, listOf()), null)

        assertEquals(400, r.statusCode.value())
        assertEquals(mapOf("mensagem" to "Pedido 80563 tem linha já faturada ou entregue no SAP e não pode ser retirado da ordem. " +
            "Use \"Importar notas e entregas do SAP\"."), r.body)
        verify(servico, never()).update(any(), any())
        verify(servico, never()).gravarRetiradas(any(), any())
        verify(batch, never()).run(any<br.andrew.sap.services.batch.BatchList>())
    }

    private fun controllerParaLeituras(pedidos: br.andrew.sap.services.documents.OrdersService): Pair<CarregamentoController, CarregamentoService> {
        val servico = mock<CarregamentoService>()
        whenever(servico.getById("5")).thenReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")))
        val inv = mock<InvoiceService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        val ent = mock<DeliveryService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        return CarregamentoController(servico, mock(), inv, ent, pedidos, mock(), mock(), mock(), mock(), mock(), mock(), true).also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() } to servico
    }

    @Test
    fun `falha ao ler o pedido a vincular nao grava nada`() {
        val pedidos = mock<br.andrew.sap.services.documents.OrdersService>()
        whenever(pedidos.getById("7")).thenThrow(RuntimeException("SL fora"))
        val (c, s) = controllerParaLeituras(pedidos)
        org.junit.jupiter.api.assertThrows<RuntimeException> { c.save(CarregamentoDto(dto(null, null).ordemCarregamento, listOf(7), listOf(), null), null) }
        verify(s, never()).update(any(), any())
        verify(s, never()).save(any())
        verify(s, never()).gravarRetiradas(any(), any())
    }

    @Test
    fun `falha na leitura do saldo das retiradas nao grava nada`() {
        val (c, s) = controllerParaLeituras(mock())
        val nova = RetiradaFatura(100, 0, 1.0)
        whenever(s.prepararRetiradas(eq(5), eq(listOf(nova)))).thenThrow(RuntimeException("saldo insuficiente"))
        org.junit.jupiter.api.assertThrows<RuntimeException> { c.save(dto(null, listOf(nova)), null) }
        verify(s, never()).update(any(), any())
        verify(s, never()).gravarRetiradas(any(), any())
    }
}
