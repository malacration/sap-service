package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.DevolvidoDaNota
import br.andrew.sap.services.comercial.devolucao.DevolvidoPorNotaService
import br.andrew.sap.services.comercial.devolucao.EntregaContrato
import br.andrew.sap.services.comercial.devolucao.ItemDevolvidoDaNota
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** GET /contrato-venda-futura/entregas/{id}: os documentos como antes, mais "devolvido" nas notas de entrega. */
class EntregasContratoHttpTest {
    private val status = mock<StatusContratoVendaFuturaService>()
    private val devolvidoPorNota = mock<DevolvidoPorNotaService>()
    private val controller = ContratoVendaFuturaController(mock(), mock(), mock(), mock(), mock(), mock(),
        mock(), mock(), mock(), mock(), mock(), mock(), 9, mock(), mock(), mock(), mock()).also { c ->
        c.statusContrato = status
        c.devolvidoPorNota = devolvidoPorNota
        c.leitura = mock()
        c.leituras = br.andrew.sap.services.comercial.leiturasDeTeste()
    }
    private val mapper = JacksonMappers.kotlin()

    private fun documento(id: Int, tipo: DocumentTypes) = Document("C1", "2026-12-22", listOf(Product("A", "200", "1", 0)), "2").also {
        it.docEntry = id; it.docNum = "$id"; it.docObjectCode = tipo; it.U_vf_estornada = 0
    }
    private val documentos = listOf(documento(1, DocumentTypes.oInvoices), documento(2, DocumentTypes.oCreditNotes), documento(3, DocumentTypes.oInvoices))

    private fun json(resposta: List<EntregaContrato>) = resposta.map { mapper.readTree(mapper.writeValueAsString(it)) }

    @Test
    fun `nota de entrega traz o devolvido, o resto do documento nao muda`() {
        whenever(status.entregas(100)).thenReturn(documentos)
        whenever(devolvidoPorNota.consultar(100)).thenReturn(mapOf(
            1 to DevolvidoDaNota(listOf(ItemDevolvidoDaNota("A", BigDecimal("200"), BigDecimal("200")))),
            2 to DevolvidoDaNota(listOf(ItemDevolvidoDaNota("A", BigDecimal("9"), BigDecimal("9"))))))
        val lidos = json(controller.entregas(100, mock()))
        assertEquals(mapper.readTree("""{"itens":[{"item":"A","faturado":200,"devolvido":200,"disponivel":0}],"completo":true}"""),
            lidos[0].get("devolvido"))
        // devolucao com o mesmo DocEntry de outra nota nao recebe o dela; nota de fora da entrega fica sem o dado
        lidos.drop(1).forEach { assertEquals(true, it.get("devolvido").isNull) }
        lidos.zip(documentos).forEach { (lido, documento) ->
            val semCampo = lido.propertyNames().filter { it != "devolvido" }.associateWith { lido.get(it) }
            val antes = mapper.readTree(mapper.writeValueAsString(documento))
            assertEquals(antes.propertyNames().associateWith { antes.get(it) }, semCampo)
        }
    }

    @Test
    @Timeout(10)
    fun `leitura do devolvido demorada nao segura a lista`() {
        assertTrue(controller.prazoDevolvido <= Duration.ofSeconds(1))
        val parada = CountDownLatch(1)
        whenever(status.entregas(any())).thenReturn(documentos)
        whenever(devolvidoPorNota.consultar(any())).thenAnswer { parada.await(); emptyMap<Int, DevolvidoDaNota>() }
        controller.prazoDevolvido = Duration.ofMillis(50)
        try {
            controller.entregas(100, mock()).also { assertEquals(3, it.size) }.forEach { assertNull(it.devolvido) }
        } finally { parada.countDown() }
    }

    @Test
    fun `sem conseguir ler o devolvido a lista sai com nulo`() {
        whenever(status.entregas(any())).thenReturn(documentos)
        whenever(devolvidoPorNota.consultar(any())).thenThrow(IllegalStateException("odbc"))
        controller.entregas(100, mock()).also { assertEquals(3, it.size) }.forEach { assertNull(it.devolvido) }
    }
}
