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
        val json = br.andrew.sap.infrastructure.odata.OData().mapper.writeValueAsString(a.linhasOrin)
        assertFalse(json.contains("\"UnitPrice\""), json)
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

    /** HMG NF 152217 line 0: 40 units, LineTotal 2762.12, line freight 640, DocTotal 2877.32 (ICMS desonerado 524.80). */
    private val nf152217 = ItensDevolucao(394, 152217, "68037", "v", listOf(
        LinhaDisponivelDevolucao(0, "PAC0000302", null, null, true, n("40"), n("22"), n("18"), n("69.053000"),
            listOf(LoteDisponivelDevolucao("S14007033", n("40"), n("22"), n("18"))))),
        emptyList(), BaseValoresDevolucao(2, n("640"), n("0"), n("-524.80"),
            listOf(ValorLinhaDevolucao(0, n("2762.12"), n("640.00"), n("-524.80")))))

    private fun devolver(qtd: String) = validador.validar(nf152217.copy(linhas = nf152217.linhas.map { it.copy(devolvido = n("0"), disponivel = n("40"), lotes = it.lotes.map { l -> l.copy(devolvido = n("0"), disponivel = n("40")) }) }),
        PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0, "PAC0000302", n(qtd),
            listOf(LotePedidoDevolucao("S14007033", n(qtd)))))), 4)

    @Test fun `estimate reproduces the DocTotal of the HMG partial ORIN 143787`() {
        val a = devolver("22")
        assertEquals(n("1519.17"), a.valorMercadoria)
        assertEquals(n("352.00"), a.valorFrete)
        assertEquals(n("1582.53"), a.valorDevolucaoEstimado)
        assertTrue(a.bloqueios.isEmpty())
        assertTrue(a.avisos.single().startsWith("Tributos e desonerações"))
    }

    @Test fun `estimate is exposed without blocking and missing inputs block`() {
        val b = validador.validar(nf152217, PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0, "PAC0000302", n("18"),
            listOf(LotePedidoDevolucao("S14007033", n("18")))))), 4)
        assertEquals(n("1242.95"), b.valorMercadoria)
        assertEquals(n("288.00"), b.valorFrete)
        assertEquals(n("1294.79"), b.valorDevolucaoEstimado)
        assertEquals(0, b.linhasOrin.single().BatchNumbers.single().BaseLineNumber)
        val semBase = validador.validar(nf152217.copy(valores = null), PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0,
            "PAC0000302", n("18"), listOf(LotePedidoDevolucao("S14007033", n("18")))))), 4)
        assertTrue(semBase.bloqueios.any { it.codigo == "ESTIMATIVA_INCOMPLETA" })
    }

    @Test fun `a line without freight notes that its freight estimate is zero`() {
        val semFrete = nf152217.copy(valores = nf152217.valores!!.copy(ajusteTributos = n("0"),
            linhas = listOf(ValorLinhaDevolucao(0, n("2762.12"), n("0"), n("0")))))
        val c = validador.validar(semFrete, PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0, "PAC0000302", n("18"),
            listOf(LotePedidoDevolucao("S14007033", n("18")))))), 4)
        assertEquals(n("0.00"), c.valorFrete)
        assertEquals(listOf("A linha 0 não carrega frete na nota; o frete estimado dela é zero."), c.avisos)
    }
}
