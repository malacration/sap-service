package br.andrew.sap.services.logistica

import br.andrew.sap.controllers.logistica.CarregamentoController
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class CarregamentoPaginaPedidosTest {
    private val servico = mock<CarregamentoService>()
    private val controller = CarregamentoController(servico, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), true)

    private fun buscar(pagina: Int) = controller.searchPedidos(null, null, 2, null, null, null, pagina, null).statusCode.value()
    private fun limites(pagina: Int) = CarregamentoService.parametrosPedidos("2026-01-01", "2026-12-31", 2, "%", null, null, pagina, 30, listOf(9), listOf(1))
        .let { it["inicio"] to it["fim"] }

    @Test
    fun `absurd page is 400 and does not reach the query`() {
        listOf(-1, Int.MIN_VALUE, CarregamentoService.MAX_PAGINA + 1, Int.MAX_VALUE).forEach { assertEquals(400, buscar(it), "$it") }
        verifyNoInteractions(servico)
    }

    @Test
    fun `normal page goes on as before, up to the limit`() {
        whenever(servico.searchPedidos(any(), any(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any())).thenReturn(emptyList<Nothing>() to false)
        listOf(0, 1, 7, CarregamentoService.MAX_PAGINA).forEach {
            assertEquals(200, buscar(it), "$it")
            verify(servico).searchPedidos(any(), any(), any(), any(), anyOrNull(), anyOrNull(), eq(it), eq(30), any())
        }
    }

    @Test
    fun `limits of the page are the same and never wrap around`() {
        assertEquals(0 to 30, limites(0))
        assertEquals(30 to 60, limites(1))
        assertEquals(210 to 240, limites(7))
        assertEquals(30_000_000 to 30_000_030, limites(CarregamentoService.MAX_PAGINA))
        assertThrows<ArithmeticException> { limites(Int.MAX_VALUE) }
    }
}
