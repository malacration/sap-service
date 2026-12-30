package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.logistica.CancelamentoRecusadoException
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.ValidacaoFechamento
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

/** O status da ordem pela API: ordem cancelada ou fechada nao volta. */
class CarregamentoStatusTest {
    private val ordens = mock<CarregamentoService>()
    private val notas = mock<InvoiceService>()
    private val trava = travaLocal()
    private val controller = CarregamentoController(ordens, mock(), notas, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), true)
        .also { it.travaCarregamento = trava }
    private val usuario = User("1", "", UserOriginEnum.EmployeesInfo, "", bussinesPlace = emptyList())

    private fun noSap(status: String) {
        whenever(ordens.getByIdComEtag(eq(5), anyOrNull())).thenReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to status)) to ETAG)
        whenever(ordens.updateIfMatch(any(), eq("5"), eq(ETAG))).thenReturn(true)
    }
    private fun mudar(status: String) = controller.atualizarStatus("5", mapOf("U_Status" to status), usuario)

    @Test
    fun `ordem cancelada ou fechada nao muda de status pela API`() {
        for (atual in listOf("Cancelado", "Fechado")) for (novo in listOf("Aberto", "Falhou")) {
            noSap(atual)
            val r = mudar(novo)
            assertEquals(400, r.statusCode.value(), "$atual -> $novo")
            assertTrue(atual in r.body.toString(), r.body.toString())
        }
        verify(ordens, never()).updateIfMatch(any(), any(), anyOrNull())
        verify(ordens, never()).update(any(), any())
    }

    @Test
    fun `ordem aberta ou que falhou muda, condicional a leitura`() {
        listOf("Aberto" to "Falhou", "Falhou" to "Aberto").forEach { (atual, novo) ->
            noSap(atual)
            assertEquals(200, mudar(novo).statusCode.value(), "$atual -> $novo")
            verify(ordens).updateIfMatch(argThat { (this as Map<*, *>)["U_Status"] == novo }, eq("5"), eq(ETAG))
        }
        whenever(ordens.updateIfMatch(any(), eq("5"), eq(ETAG))).thenReturn(false)
        mudar("Aberto").let { r -> assertEquals(400, r.statusCode.value()); assertTrue("recarregue" in r.body.toString()) }
        verify(ordens, never()).update(any(), any())
    }

    @Test
    fun `cancelar pelo status e recusado e aponta para o cancel`() {
        listOf("Aberto", "Falhou").forEach { atual ->
            noSap(atual)
            listOf("Cancelado", "cancelado").forEach { novo ->
                val r = mudar(novo)
                assertEquals(400, r.statusCode.value())
                assertTrue("/carregamento/5/cancel" in r.body.toString(), r.body.toString())
            }
        }
        verify(ordens, never()).updateIfMatch(any(), any(), anyOrNull())
        verify(ordens, never()).update(any(), any())
    }

    @Test
    fun `cancel leva ao servico as notas ligadas e responde a recusa com 400`() {
        val nota = Invoice("C1", null, listOf(), "2").also { it.docEntry = 90; it.docNum = "1090" }
        whenever(notas.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf(nota))
        whenever(ordens.cancelar(eq("5"), any(), eq(listOf(nota)), any())).thenThrow(CancelamentoRecusadoException("ja tem nota 1090"))
        val r = controller.cancel("5", usuario)
        assertEquals(400, r.statusCode.value())
        assertTrue("1090" in r.body.toString())
    }

    @Test
    fun `cancel espera o envio de notas ainda sem resultado`() {
        trava.anotarEnvio(5, "x", java.time.Duration.ofMinutes(1))
        assertThrows<OperacaoIncertaException> { controller.cancel("5", usuario) }
        verifyNoInteractions(ordens)
    }

    @Test
    fun `fechar pela tela continua com a conferencia de cobertura`() {
        whenever(ordens.validarFechamento(5)).thenReturn(ValidacaoFechamento(null, ETAG))
        whenever(ordens.updateIfMatch(any(), eq("5"), eq(ETAG))).thenReturn(true)
        assertEquals(200, mudar("Fechado").statusCode.value())
        whenever(ordens.validarFechamento(5)).thenReturn(ValidacaoFechamento("pedido sem nota", ETAG))
        assertEquals(400, mudar("Fechado").statusCode.value())
        verify(ordens).updateIfMatch(any(), any(), anyOrNull())
    }

    private companion object { const val ETAG = "W/\"3\"" }
}
