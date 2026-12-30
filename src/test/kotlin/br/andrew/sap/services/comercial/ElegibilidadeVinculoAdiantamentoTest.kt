package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

class ElegibilidadeVinculoAdiantamentoTest {
    private fun v(s: String) = BigDecimal(s)
    private val contexto = ContextoVinculo(1, "C1", 2, v("100.00"), true, v("0.10"), v("1.00"))
    private val candidato = CandidatoVinculo(2, "C1", 2, true, false, false, v("100.00"), v("100.00"),
        true, v("0.00"), false, null, false, CLIENTES, CLIENTES)
    private val antigo = AdiantamentoParaSubstituir(false, false, true, v("0.00"), v("0.00"), v("0.00"), true,
        v("0.00"), false, true, emptyList())

    @Test
    fun `aceita exato e ate dez centavos a menos, mas nao valor maior ou diferenca superior`() {
        assertTrue(avaliarCandidatoVinculo(candidato, contexto).elegivel)
        assertTrue(avaliarCandidatoVinculo(candidato.copy(total = v("99.90"), pago = v("99.90")), contexto).elegivel)
        assertFalse(avaliarCandidatoVinculo(candidato.copy(total = v("99.89"), pago = v("99.89")), contexto).elegivel)
        assertFalse(avaliarCandidatoVinculo(candidato.copy(total = v("100.01"), pago = v("100.01")), contexto).elegivel)
    }

    @Test
    fun `bloqueia candidato sem pagamento, ja usado, de outro cliente, filial ou contrato`() {
        listOf(
            candidato.copy(pago = v("99.98")), candidato.copy(parcelasQuitadas = false),
            candidato.copy(apropriado = v("0.01")), candidato.copy(conciliadoForaRecebimento = true),
            candidato.copy(cliente = "C2"), candidato.copy(filial = 3), candidato.copy(contratoAtual = 3),
            candidato.copy(outroPedidoAberto = true), candidato.copy(contaControle = OUTRA),
            candidato.copy(cancelado = true), candidato.copy(devolvido = true), candidato.copy(invoice = false),
        ).forEach { assertFalse(avaliarCandidatoVinculo(it, contexto).elegivel) }
        assertTrue(avaliarCandidatoVinculo(candidato.copy(contratoAtual = 1), contexto).elegivel)
        assertFalse(avaliarCandidatoVinculo(candidato, contexto.copy(contratoPermitido = false)).elegivel)
    }

    @Test
    fun `tolerancia deve caber no spread`() {
        assertThrows<IllegalArgumentException> { contexto.copy(tolerancia = v("1.01")) }
        assertThrows<IllegalArgumentException> { contexto.copy(tolerancia = v("-0.01")) }
    }

    /**
     * Contas de producao em 2026-12-29: os 1.033 adiantamentos de venda futura e 5.947 dos outros estao em 1.1.2.001.00001, a conta do
     * cadastro do cliente. Na redutora 2.1.2.001.00004 (venda-futura.conta-controle) nao ha nenhum: exigi-la recusava todos.
     */
    @Test
    fun `aceita o adiantamento na conta do cadastro do cliente, e nao na redutora nem em outra`() {
        val motivo = listOf("Conta de controle diferente")
        fun motivos(adiantamento: String, cliente: String) =
            avaliarCandidatoVinculo(candidato.copy(contaControle = adiantamento, contaCliente = cliente), contexto).motivos
        assertEquals(emptyList<String>(), motivos(CLIENTES, CLIENTES))
        assertEquals(motivo, motivos(REDUTORA, CLIENTES))
        assertEquals(motivo, motivos(OUTRA, CLIENTES))
        assertEquals(motivo, motivos(CLIENTES, OUTRA))
        assertEquals(motivo, motivos("", ""))
        assertEquals(motivo, motivos(CLIENTES, ""))
    }

    private companion object {
        const val CLIENTES = "1.1.2.001.00001"
        const val OUTRA = "1.1.2.004.00001"
        const val REDUTORA = "2.1.2.001.00004"
    }

    @Test
    fun `antigo exige nenhum pagamento, uso ou boleto nao cancelado`() {
        assertTrue(avaliarAdiantamentoParaSubstituir(antigo).isEmpty())
        assertTrue(avaliarAdiantamentoParaSubstituir(antigo.copy(boletosStatus = listOf("Cancelado"))).isEmpty())
        listOf(
            antigo.copy(pago = v("0.01")), antigo.copy(pagoCabecalho = v("0.01")), antigo.copy(pagoParcelas = v("0.01")),
            antigo.copy(parcelasVerificadas = false),
            antigo.copy(apropriado = v("0.01")), antigo.copy(conciliado = true),
            antigo.copy(bankplusVerificado = false),
            antigo.copy(boletosStatus = listOf(null)), antigo.copy(boletosStatus = listOf("Aguardando Cancelamento")),
            antigo.copy(boletosStatus = listOf("Baixado")), antigo.copy(aberto = false),
        ).forEach { assertTrue(avaliarAdiantamentoParaSubstituir(it).isNotEmpty()) }
    }
}
