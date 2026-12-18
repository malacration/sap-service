package br.andrew.sap.services.comercial.devolucao.v2

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class SelecaoDevolucaoEntregaTest {
    private fun n(value: String) = BigDecimal(value)
    private val itens = ItensDevolucao(1, 2, "3", "v1", listOf(
        LinhaDisponivelDevolucao(3, "A", null, null, true, n("5"), n("0"), n("5"), n("10"),
            listOf(LoteDisponivelDevolucao("X", n("2"), n("0"), n("2")),
                LoteDisponivelDevolucao("Y", n("3"), n("0"), n("3")))),
        LinhaDisponivelDevolucao(7, "A", null, null, false, n("4"), n("0"), n("4"), n("4"), emptyList()),
    ), emptyList())
    private val primeira = LinhaPedidoDevolucao(3, "A", n("3"),
        listOf(LotePedidoDevolucao("Y", n("2")), LotePedidoDevolucao("X", n("1"))))
    private val segunda = LinhaPedidoDevolucao(7, "A", n("1"), emptyList())
    private val validador = SelecaoDevolucaoEntrega()

    @Test fun `sparse invoice lines use ORIN positions and canonical ordering`() {
        val a = validador.validar(itens, PedidoDevolucaoEntrega("12345678", listOf(segunda, primeira)), 3)
        val b = validador.validar(itens, PedidoDevolucaoEntrega("12345678", listOf(primeira.copy(lotes = primeira.lotes.reversed()), segunda)), 3)
        assertEquals(a.assinaturaSelecao, b.assinaturaSelecao)
        assertEquals(listOf(3, 7), a.linhasOrin.map { it.BaseLine })
        assertEquals(listOf(0, 0), a.linhasOrin[0].BatchNumbers.map { it.BaseLineNumber })
        assertEquals(listOf("X", "Y"), a.linhasOrin[0].BatchNumbers.map { it.BatchNumber })
        assertTrue(a.bloqueios.any { it.codigo == "ESTIMATIVA_INCOMPLETA" })
    }

    @Test fun `rejects duplicates, unknown batches, wrong item, excess precision and balances`() {
        val invalidas = listOf(
            listOf(primeira, primeira),
            listOf(primeira.copy(item = "B")),
            listOf(primeira.copy(quantidade = n("3.0001"))),
            listOf(primeira.copy(lotes = listOf(LotePedidoDevolucao("Z", n("3"))))),
            listOf(primeira.copy(lotes = listOf(LotePedidoDevolucao("X", n("3"))))),
            listOf(primeira.copy(lotes = listOf(LotePedidoDevolucao("X", n("1"))))),
            listOf(segunda.copy(lotes = listOf(LotePedidoDevolucao("X", n("1"))))),
        )
        invalidas.forEach { linhas ->
            assertThrows(IllegalArgumentException::class.java) {
                validador.validar(itens, PedidoDevolucaoEntrega("12345678", linhas), 3)
            }
        }
    }
}
