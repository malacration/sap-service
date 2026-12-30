package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.PedidoVinculoAdiantamento
import br.andrew.sap.services.comercial.VinculoAdiantamentoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal

/** O papel vf_adiantamento nao da acesso a contrato de outra filial; o id da operacao cobre o pedido inteiro. */
class VinculoAdiantamentoAcessoTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val vinculo = mock<VinculoAdiantamentoService>()
    private val operacoes = mock<br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura>()
    private val controller = VinculoAdiantamentoController(vinculo, operacoes, mock(), mock(), contratos,
        br.andrew.sap.services.comercial.leiturasDeTeste())

    init {
        val contrato = Contrato(1, "C1", mutableListOf(Item("A", "Produto A", 1.0, 1.0, 1.0, 0.0, 0.0, "SC")), 45, "X", 2).also { it.DocEntry = 700 }
        whenever(contratos.getById(700)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
    }

    private fun usuario(filiais: List<Int>, roles: List<String> = listOf("vf_adiantamento")) =
        User("9", "Fulano", UserOriginEnum.EmployeesInfo, "u", bussinesPlace = filiais, roles = roles)

    @Test fun `outra filial nao ve nem mexe nos adiantamentos`() {
        val fora = usuario(listOf(4))
        listOf<() -> Unit>(
            { controller.candidatos(700, listOf(), fora) },
            { controller.vincular(700, PedidoVinculoAdiantamento(10, listOf(), BigDecimal.ONE), fora) },
            { controller.devolver(700, 10, fora) },
            { controller.operacao(700, "x", fora) },
        ).forEach { chamada ->
            val erro = assertThrows<ResponseStatusException> { chamada() }
            assertEquals(HttpStatus.FORBIDDEN, erro.statusCode)
        }
        verifyNoInteractions(vinculo, operacoes)
    }

    @Test fun `mesma filial e admin passam`() {
        controller.candidatos(700, listOf(), usuario(listOf(2)))
        controller.candidatos(700, listOf(), usuario(listOf(), listOf("admin")))
        verify(vinculo, org.mockito.kotlin.times(2)).previa(700, listOf())
    }

    @Test fun `id da operacao muda com os substituidos e o valor`() {
        val base = VinculoAdiantamentoService.operacao(700, 10, listOf(1, 2), BigDecimal("100.00"))
        assertEquals(base, VinculoAdiantamentoService.operacao(700, 10, listOf(2, 1), BigDecimal("100")))
        assertNotEquals(base, VinculoAdiantamentoService.operacao(700, 10, listOf(1), BigDecimal("100")))
        assertNotEquals(base, VinculoAdiantamentoService.operacao(700, 10, listOf(1, 2), BigDecimal("90")))
    }
}
