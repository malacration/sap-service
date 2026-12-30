package br.andrew.sap.controllers.documents

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.Quotation
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate

class RetiradaTravaTest {
    @Test fun `cotacao e pedido de contrato ocupado nao sao gravados`() {
        val trava = TravaContratoVendaFutura(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java), true)
        val cotacoes = mock<br.andrew.sap.services.documents.QuotationsService>()
        val pedidos = mock<br.andrew.sap.services.documents.OrdersService>()
        val c = QuotationsController(cotacoes, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), false)
            .also { it.travaContrato = trava; it.contratosVendaFutura = mock() }
        val p = OrderSalesController(pedidos, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), false, false)
            .also { it.travaContrato = trava; it.contratosVendaFutura = mock() }
        val admin = User("99", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(), listOf("admin"))
        val cotacao = Quotation("C1", null, listOf(), "2").also { it.U_venda_futura = 658 }
        val pedido = OrderSales("C1", null, listOf(), "2").also { it.U_venda_futura = 658 }
        trava.executar(658) {
            assertThrows<ContratoOcupadoException> { c.saveForAngular(cotacao, admin) }
            assertThrows<ContratoOcupadoException> { p.saveForAngular(pedido, admin) }
        }
        verifyNoInteractions(cotacoes, pedidos)
    }
}
