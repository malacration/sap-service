package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.logistica.LogisticaPayload
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.documents.DeliveryService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.logistica.CarregamentoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class CarregamentoLogisticaFreteTest {

    private fun controller(status: String, notas: List<Document> = listOf()): Pair<CarregamentoController, CarregamentoService> {
        val servico = mock<CarregamentoService>()
        whenever(servico.getById("5")).thenReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to status)))
        val inv = mock<InvoiceService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(notas) }
        val ent = mock<DeliveryService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        return CarregamentoController(servico, mock(), inv, ent, mock(), mock(), mock(), mock(), mock(), mock(), mock(), true) to servico
    }

    private fun payload(frete: Double?) = LogisticaPayload(null, null, null, null).also { it.U_custoFrete = frete }

    @Test
    fun `envia U_custoFrete com valor e nulo sem exigir placa ou motorista`() {
        for (v in listOf(150.5, null)) {
            val (c, s) = controller("Aberto")
            assertEquals(200, c.updateLogistica("5", payload(v), mock<User>()).statusCode.value())
            val m = argumentCaptor<Any>()
            verify(s).update(m.capture(), eq("5"))
            @Suppress("UNCHECKED_CAST") val enviado = m.firstValue as Map<String, Any?>
            assertEquals(true, enviado.containsKey("U_custoFrete")); assertEquals(v, enviado["U_custoFrete"])
        }
    }

    @Test
    fun `recusa custo negativo, ordem fechada e ordem com notas`() {
        val (c, s) = controller("Aberto")
        val r = c.updateLogistica("5", payload(-1.0), mock<User>())
        assertEquals(400, r.statusCode.value())
        assertEquals(mapOf("mensagem" to "Custo do frete não pode ser negativo."), r.body)
        assertEquals(400, controller("Fechado").first.updateLogistica("5", payload(10.0), mock<User>()).statusCode.value())
        assertEquals(400, controller("Aberto", listOf(Document("C", null, listOf(), "2"))).first.updateLogistica("5", payload(10.0), mock<User>()).statusCode.value())
        verify(s, never()).update(any(), any())
    }

    @Test
    fun `custo ausente no JSON nao e enviado, null explicito limpa`() {
        val m = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()
        val base = """"U_placa":"ABC1D23","U_motorista":null,"U_capacidadeCaminhao":null,"U_transportadora":null"""
        val ausente = m.readValue("{$base}", LogisticaPayload::class.java)
        val nulo = m.readValue("{$base,\"U_custoFrete\":null}", LogisticaPayload::class.java)
        val valor = m.readValue("{$base,\"U_custoFrete\":12.5}", LogisticaPayload::class.java)
        assertEquals(listOf(false, true, true), listOf(ausente, nulo, valor).map { it.custoFreteEnviado })
        val (c, s) = controller("Aberto")
        c.updateLogistica("5", ausente, mock<User>())
        val cap = argumentCaptor<Any>()
        verify(s).update(cap.capture(), eq("5"))
        @Suppress("UNCHECKED_CAST") assertEquals(false, (cap.firstValue as Map<String, Any?>).containsKey("U_custoFrete"))
    }

    @Test
    fun `salvar ordem ignora U_custoFrete`() {
        val o = br.andrew.sap.model.logistica.Carregamento(null, null, null, U_filial = null, U_placa = null, U_motorista = null, U_capacidadeCaminhao = null, U_transportadora = null).also { it.U_custoFrete = 99.0 }
        o.ignorarCustoFrete()
        val json = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().rebuild().changeDefaultPropertyInclusion { it.withValueInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) }.build().writeValueAsString(o)
        assertEquals(false, json.contains("U_custoFrete"))
    }

    @Test
    fun `rota legada save-carregamento nao envia U_custoFrete`() {
        val (c, s) = controller("Aberto")
        whenever(s.save(any())).thenReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")))
        val o = br.andrew.sap.model.logistica.Carregamento(null, null, null, U_filial = null, U_placa = null, U_motorista = null, U_capacidadeCaminhao = null, U_transportadora = null).also { it.U_custoFrete = 99.0 }
        c.saveCarregamento(o)
        val cap = argumentCaptor<br.andrew.sap.model.logistica.Carregamento>()
        verify(s).save(cap.capture())
        val json = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().rebuild().changeDefaultPropertyInclusion { it.withValueInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) }.build().writeValueAsString(cap.firstValue)
        assertEquals(false, json.contains("U_custoFrete"))
    }
}
