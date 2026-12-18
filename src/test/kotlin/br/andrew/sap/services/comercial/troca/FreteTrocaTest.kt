package br.andrew.sap.services.comercial.troca

import br.andrew.sap.model.self.vendafutura.TipoFrete
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** Regra do frete na troca (issue do frete da troca, regras 1-5 e decisao P1). */
class FreteTrocaTest {

    private fun bd(v: String) = BigDecimal(v)

    private fun saldo(frete: String, qtd: String, freteFaturado: String = "0", qtdFaturada: String = "0") =
        SaldoFreteContrato(bd(frete).subtract(bd(freteFaturado)), bd(qtd).subtract(bd(qtdFaturada)), bd(freteFaturado), bd(qtdFaturada))

    private var referenciaUsada: Double? = null

    /** Regiao hipotetica da issue: 322 km, custo R$ 1,00/sc, faixas 50/100/200 a 7,00/6,65/6,35 por 100 km. */
    private val tabelaExemplo: (Double) -> FreteTabela = { ref ->
        referenciaUsada = ref
        val faixa = listOf(200 to 6.35, 100 to 6.65, 50 to 7.00).firstOrNull { ref >= it.first }
        if (faixa == null) FreteTabela("R", 36, 322.0, null, null, 1.0, ref, 50, null)
        else FreteTabela("R", 36, 322.0, faixa.first, faixa.second, 1.0, ref, 50,
            BigDecimal((3.22 * faixa.second + 1.0).toString()).setScale(4, java.math.RoundingMode.HALF_UP))
    }

    private fun entrada(tipo: TipoFrete = TipoFrete.ENTREGA, frete: String, qtdAtual: String, add: String, rem: String,
                        saldo: SaldoFreteContrato, manual: String? = null, tabela: (Double) -> FreteTabela = tabelaExemplo) =
        EntradaFreteTroca(tipo, bd(frete), bd(qtdAtual), bd(add), bd(rem), saldo, manual?.let { bd(it) }, tabela)

    @Test
    fun `contrato 517 - remover 10 sc abate pelo residual de R$ 6 e o frete vai a 120`() {
        val r = FreteTroca.calcular(entrada(frete = "180", qtdAtual = "30", add = "0", rem = "10",
            saldo = saldo("180", "30", "120", "20")))
        assertEquals(bd("120.00"), r.freteNovo)
        assertEquals(BaseFrete.RESIDUAL, r.removido!!.base)
        assertEquals(bd("60.00"), r.removido!!.total)
        assertEquals(bd("6.0000"), r.removido!!.porUnidade)
        assertNull(referenciaUsada, "remocao nunca consulta a tabela")
    }

    @Test
    fun `contrato 658 em 09-12 - remover 16 sc pelo residual de R$ 7,20 da 2764,80`() {
        val r = FreteTroca.calcular(entrada(frete = "2880", qtdAtual = "400", add = "0", rem = "16",
            saldo = saldo("2880", "400", "1368", "190")))
        assertEquals(bd("2764.80"), r.freteNovo)
        assertEquals(bd("7.2000"), r.removido!!.porUnidade)
    }

    @Test
    fun `trocar produto pela mesma quantidade nao muda o frete`() {
        val r = FreteTroca.calcular(entrada(frete = "2880", qtdAtual = "400", add = "17", rem = "17", saldo = saldo("2880", "400")))
        assertEquals(bd("2880"), r.freteNovo)
        assertNull(r.adicionado)
        assertNull(r.removido)
        assertNull(referenciaUsada)
    }

    @Test
    fun `so a quantidade liquida paga frete - 1 sai e 17 entram cobra 16 com faixa pelo total depois da troca`() {
        val r = FreteTroca.calcular(entrada(frete = "2880", qtdAtual = "400", add = "17", rem = "1", saldo = saldo("2880", "400")))
        assertEquals(416.0, referenciaUsada)
        assertEquals(BaseFrete.TABELA, r.adicionado!!.base)
        assertEquals(bd("16"), r.adicionado!!.quantidade)
        assertEquals(bd("21.4470"), r.adicionado!!.porUnidade)
        assertEquals(bd("343.15"), r.adicionado!!.total)
        assertEquals(bd("3223.15"), r.freteNovo)
        assertEquals(200, r.adicionado!!.tabela!!.faixaQuantidade)
    }

    @Test
    fun `remover nunca aumenta o frete, mesmo com a tabela mais cara`() {
        val caro: (Double) -> FreteTabela = { FreteTabela("R", 1, 1000.0, 1, 99.0, 0.0, it, null, bd("990")) }
        val r = FreteTroca.calcular(entrada(frete = "180", qtdAtual = "30", add = "5", rem = "10",
            saldo = saldo("180", "30"), tabela = caro))
        assertTrue(r.freteNovo <= bd("180"))
        assertEquals(bd("150.00"), r.freteNovo)
    }

    @Test
    fun `sem saldo de frete nada e abatido e o frete fica`() {
        val r = FreteTroca.calcular(entrada(frete = "180", qtdAtual = "30", add = "0", rem = "5",
            saldo = saldo("180", "30", "180", "25")))
        assertEquals(bd("180"), r.freteNovo)
        assertTrue(r.avisos.isNotEmpty())
    }

    @Test
    fun `abaixo do minimo depois da troca mantem o frete por unidade do contrato e avisa`() {
        val r = FreteTroca.calcular(entrada(frete = "216", qtdAtual = "30", add = "5", rem = "0", saldo = saldo("216", "30")))
        assertEquals(35.0, referenciaUsada)
        assertEquals(BaseFrete.CONTRATO_ABAIXO_MINIMO, r.adicionado!!.base)
        assertEquals(bd("7.2000"), r.adicionado!!.porUnidade)
        assertEquals(bd("252.00"), r.freteNovo)
        assertTrue(r.erros.isEmpty())
        assertTrue(r.avisos.single().contains("minimo de entrega"))
    }

    @Test
    fun `frete digitado cobra so a quantidade liquida, sem piso, e exige liberacao`() {
        val r = FreteTroca.calcular(entrada(frete = "2880", qtdAtual = "400", add = "17", rem = "1",
            saldo = saldo("2880", "400"), manual = "0.50"))
        assertTrue(r.exigeLiberacaoFrete)
        assertEquals(BaseFrete.MANUAL, r.adicionado!!.base)
        assertEquals(bd("8.00"), r.adicionado!!.total)
        assertNull(referenciaUsada, "frete digitado nao consulta regiao")
    }

    @Test
    fun `frete digitado sem quantidade adicionada e recusado`() {
        val r = FreteTroca.calcular(entrada(frete = "2880", qtdAtual = "400", add = "1", rem = "1",
            saldo = saldo("2880", "400"), manual = "5"))
        assertFalse(r.erros.isEmpty())
        assertFalse(r.exigeLiberacaoFrete)
    }

    @Test
    fun `retirada nao tem frete e nao consulta regiao`() {
        val r = FreteTroca.calcular(entrada(TipoFrete.RETIRADA, frete = "0", qtdAtual = "30", add = "20", rem = "0", saldo = saldo("0", "30")))
        assertEquals(bd("0"), r.freteNovo)
        assertTrue(r.erros.isEmpty())
        assertNull(r.adicionado)
        assertNull(referenciaUsada)
    }

    @Test
    fun `retirada com frete ou com frete digitado e recusada`() {
        assertFalse(FreteTroca.calcular(entrada(TipoFrete.RETIRADA, frete = "10", qtdAtual = "30", add = "1", rem = "0",
            saldo = saldo("10", "30"))).erros.isEmpty())
        assertFalse(FreteTroca.calcular(entrada(TipoFrete.RETIRADA, frete = "0", qtdAtual = "30", add = "1", rem = "0",
            saldo = saldo("0", "30"), manual = "1")).erros.isEmpty())
    }

    @Test
    fun `entrega com frete zero e bloqueada, sem cobrar tabela`() {
        val r = FreteTroca.calcular(entrada(frete = "0", qtdAtual = "30", add = "10", rem = "0", saldo = saldo("0", "30")))
        assertTrue(r.erros.single().contains("Contrato de entrega sem valor de frete"))
        assertNull(referenciaUsada)
        assertEquals(bd("0"), r.freteNovo)
    }

    @Test
    fun `contrato sem tipo de frete e bloqueado`() {
        val r = FreteTroca.calcular(entrada(TipoFrete.INDEFINIDO, frete = "100", qtdAtual = "30", add = "1", rem = "0", saldo = saldo("100", "30")))
        assertTrue(r.erros.single().contains("entrega ou retirada"))
    }

    @Test
    fun `cadastro de frete faltando vira erro legivel`() {
        val r = FreteTroca.calcular(entrada(frete = "100", qtdAtual = "30", add = "10", rem = "0", saldo = saldo("100", "30"),
            tabela = { throw Exception("A localidade 36 nao esta vinculada a regiao de frete X") }))
        assertTrue(r.erros.single().contains("nao esta vinculada"))
        assertEquals(bd("100"), r.freteNovo)
    }
}
