package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.ContratoOcupadoException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate

class TravaAlteracaoContratoTest {
    private val admin = br.andrew.sap.model.authentication.User("99", "Admin", br.andrew.sap.model.authentication.UserOriginEnum.EmployeesInfo,
        "a", "", "", listOf(), listOf("admin"))

    @Test
    fun `contrato ocupado bloqueia localidade antes de ler ou escrever`() {
        val contratos = mock<br.andrew.sap.services.comercial.ContratoVendaFuturaService>()
        val condicao = mock<br.andrew.sap.services.comercial.CondicaoPagamentoContratoService>()
        val trava = TravaContratoVendaFutura(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java), true)
        val controller = ContratoVendaFuturaController(contratos, mock(), mock(), mock(), mock(), mock(),
            mock(), mock(), mock(), mock(), mock(), mock(), 9, mock(), mock(), condicao, mock()).also { it.travaContrato = trava }
        trava.executar(1) {
            assertThrows<ContratoOcupadoException> { controller.atribuiLocalidade(1, 10, admin) }
        }
        verifyNoInteractions(contratos, condicao)
    }

    @Test
    fun `localidade ja definida nao e trocada e repetir a mesma nao grava`() {
        val contratos = mock<br.andrew.sap.services.comercial.ContratoVendaFuturaService>()
        val frete = mock<br.andrew.sap.services.comercial.FreteContratoService>()
        val contrato = br.andrew.sap.model.self.vendafutura.Contrato(10, "C1", mutableListOf(), 1, "Cliente", 2)
            .also { it.DocEntry = 1; it.U_Localidade = 10 }
        org.mockito.kotlin.whenever(contratos.getById(1)).thenReturn(br.andrew.sap.infrastructure.odata.OData().let {
            br.andrew.sap.infrastructure.odata.OData(linkedMapOf("value" to it.mapper.writeValueAsString(contrato))) })
        val trava = TravaContratoVendaFutura(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java), true)
        val controller = ContratoVendaFuturaController(contratos, mock(), mock(), mock(), mock(), mock(),
            mock(), mock(), mock(), mock(), mock(), mock(), 9, mock(), frete, mock(), mock()).also { it.travaContrato = trava }
        val recusa = assertThrows<org.springframework.web.server.ResponseStatusException> { controller.atribuiLocalidade(1, 20, admin) }
        org.junit.jupiter.api.Assertions.assertEquals(409, recusa.statusCode.value())
        org.junit.jupiter.api.Assertions.assertEquals(10, controller.atribuiLocalidade(1, 10, admin).U_Localidade)
        org.mockito.kotlin.verify(contratos, org.mockito.kotlin.never()).update(org.mockito.kotlin.any<Any>(), org.mockito.kotlin.any())
        verifyNoInteractions(frete)
    }
}
