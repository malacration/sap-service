package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.TipoFrete
import br.andrew.sap.services.cadastro.SalesPersonsService
import br.andrew.sap.services.integracao.From
import br.andrew.sap.services.integracao.MailService
import br.andrew.sap.services.integracao.MyMailMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class AvisoTipoFreteContratoServiceTest {

    private val vendedores = mock<SalesPersonsService>()
    private val mail = mock<MailService>()
    private val service = AvisoTipoFreteContratoService(vendedores, mail)

    private fun contrato(tipo: TipoFrete, frete: Double) =
        Contrato(79769, "C0001", mutableListOf(Item("A", "", 1.0, 1.0, 1.0, 0.0, 0.0, "SC")), 7, "Cliente Fulano", 2, frete).also {
            it.DocEntry = 700; it.U_tipoFrete = tipo.name
        }

    private fun vendedorComEmail(email: String?) {
        val json = """{"SalesEmployeeCode":7,"SalesEmployeeName":"Vendedor","Email":${email?.let { "\"$it\"" } ?: "null"},"Active":"tYES"}"""
        whenever(vendedores.getById(7)).doReturn(OData(linkedMapOf("value" to json)))
    }

    @Test
    fun `os tres casos de inconsistencia`() {
        assertNotNull(service.inconsistencia(TipoFrete.ENTREGA, 0.0))
        assertNotNull(service.inconsistencia(TipoFrete.RETIRADA, 10.0))
        assertNotNull(service.inconsistencia(TipoFrete.INDEFINIDO, 10.0))
        assertNull(service.inconsistencia(TipoFrete.ENTREGA, 10.0))
        assertNull(service.inconsistencia(TipoFrete.RETIRADA, 0.0))
    }

    @Test
    fun `entrega sem frete avisa o vendedor uma vez, sem dado do cliente`() {
        vendedorComEmail("vendedor@empresa.com.br")
        service.avisar(contrato(TipoFrete.ENTREGA, 0.0))
        service.avisar(contrato(TipoFrete.ENTREGA, 0.0))

        val msg = argumentCaptor<MyMailMessage>()
        verify(mail, times(1)).sendEmail(msg.capture(), any())
        assertEquals("vendedor@empresa.com.br", msg.firstValue.to.single().email)
        assertEquals(From.COMERCIAL, msg.firstValue.from)
        assertFalse(msg.firstValue.body.contains("Fulano"))
        assertFalse(msg.firstValue.body.contains("C0001"))
    }

    @Test
    fun `contrato coerente nao avisa`() {
        service.avisar(contrato(TipoFrete.ENTREGA, 100.0))
        verify(mail, never()).sendEmail(any(), any())
    }

    @Test
    fun `vendedor sem e-mail so registra em log e nao quebra`() {
        vendedorComEmail(null)
        service.avisar(contrato(TipoFrete.RETIRADA, 10.0))
        verify(mail, never()).sendEmail(any(), any())
    }

    @Test
    fun `falha no envio nao propaga`() {
        vendedorComEmail("vendedor@empresa.com.br")
        whenever(mail.sendEmail(any(), any())).thenThrow(RuntimeException("smtp fora"))
        service.avisar(contrato(TipoFrete.INDEFINIDO, 0.0))
    }
}
