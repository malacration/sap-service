package br.andrew.sap.services.comercial

import br.andrew.sap.services.comercial.devolucao.DevolucaoEntregaVendaFuturaService.Companion.avisoValorLiberado
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class MoedaTest {
    private fun v(valor: String) = BigDecimal(valor)

    @Test
    fun `valor sai em reais com milhar e centavos`() {
        assertEquals("R$ 13.394,86", v("13394.86").emReais())
        assertEquals("R$ 1.234.567,00", v("1234567").emReais())
        assertEquals("R$ 0,72", v("0.715").emReais())
        assertEquals("R$ 0,00", BigDecimal.ZERO.emReais())
    }

    @Test
    fun `preco por unidade guarda ate quatro casas`() {
        assertEquals("R$ 3,125", v("3.1250").emReaisPorUnidade())
        assertEquals("R$ 5,00", v("5").emReaisPorUnidade())
    }

    @Test
    fun `saldo de conta diz a natureza em vez do sinal`() {
        assertEquals("R$ 138,34 a crédito", v("-138.34").emReaisComNatureza())
        assertEquals("R$ 138,34 a débito", v("138.34").emReaisComNatureza())
        assertEquals("R$ 0,00", BigDecimal.ZERO.emReaisComNatureza())
    }

    /** Contrato 695: o aviso dizia que tudo ficava de credito, e a tabela mostrava 12.725,12 de volta na nota. */
    @Test
    fun `aviso da devolucao usa os mesmos valores da tabela`() {
        assertEquals("A devolução libera R$ 13.394,86 que estavam apropriados nesta nota. Desse saldo do contrato, R$ 12.725,12 " +
            "voltam para esta nota e R$ 6.227,84 ficam disponíveis para outras notas do contrato. " +
            "A devolução de dinheiro ao cliente é feita com o financeiro.",
            avisoValorLiberado(v("13394.86"), v("12725.12"), v("6227.84"), conferido = true))
    }

    @Test
    fun `aviso da devolucao total diz so o que fica no contrato`() {
        assertEquals("A devolução libera R$ 100,00 que estavam apropriados nesta nota. O contrato fica com R$ 150,00 disponíveis " +
            "para outras notas. A devolução de dinheiro ao cliente é feita com o financeiro.",
            avisoValorLiberado(v("100"), BigDecimal.ZERO, v("150"), conferido = true))
    }

    @Test
    fun `sem conferir os adiantamentos o aviso nao promete destino`() {
        assertEquals("A devolução libera R$ 100,00 que estavam apropriados nesta nota. " +
            "A devolução de dinheiro ao cliente é feita com o financeiro.",
            avisoValorLiberado(v("100"), v("90"), BigDecimal.ZERO, conferido = false))
    }
}
