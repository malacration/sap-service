package br.andrew.sap.services.comercial

import br.andrew.sap.model.payment.PaymentDueDates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/** Exemplos da task "Criar funcao para equalizar titulos financeiros", com a regra "completar cada parcela". */
class PlanejarEqualizacaoTest {
    private val hoje = LocalDate.of(2026, 12, 17)
    private fun d(dias: Long) = hoje.plusDays(dias)
    private fun v(s: String) = BigDecimal(s)
    private fun parcelas(vararg p: Pair<String, LocalDate>) = p.map { PaymentDueDates(v(it.first), it.second) }
    private fun plano(p: PlanoEqualizacao) = p.parcelas.map { it.valor.stripTrailingZeros().toPlainString() to it.vencimento }

    @Test
    fun `contrato de 10 mil com 9 mil pagos gera 1 mil`() {
        val r = planejarEqualizacao(parcelas("10000" to d(30)), listOf(TituloMantido(d(30), v("9000"))), hoje)
        assertEquals(listOf("1000" to d(30)), plano(r))
    }

    @Test
    fun `tres parcelas com 5 mil e 3 mil completam a segunda e geram a terceira`() {
        val r = planejarEqualizacao(parcelas("5000" to d(30), "5000" to d(60), "5000" to d(90)),
            listOf(TituloMantido(d(30), v("5000")), TituloMantido(d(62), v("3000"))), hoje)
        assertEquals(listOf("2000" to d(62), "5000" to d(90)), plano(r))
    }

    @Test
    fun `falta de parcela vencida vai para a proxima`() {
        val r = planejarEqualizacao(parcelas("5000" to d(-10), "5000" to d(20)), listOf(TituloMantido(d(-10), v("4000"))), hoje)
        assertEquals(listOf("6000" to d(20)), plano(r))
    }

    @Test
    fun `parcela com titulo acima do valor abate da seguinte`() {
        val r = planejarEqualizacao(parcelas("5000" to d(30), "5000" to d(60)), listOf(TituloMantido(d(30), v("6000"))), hoje)
        assertEquals(listOf("4000" to d(60)), plano(r))
    }

    @Test
    fun `excesso no fim abate das parcelas novas e nunca passa do total`() {
        val r = planejarEqualizacao(parcelas("5000" to d(30), "5000" to d(60)), listOf(TituloMantido(d(60), v("7000"))), hoje)
        assertEquals(listOf("3000" to d(30)), plano(r))
    }

    @Test
    fun `tudo vencido volta como sobra`() {
        val r = planejarEqualizacao(parcelas("5000" to d(-40), "5000" to d(-10)), listOf(TituloMantido(d(-40), v("5000"))), hoje)
        assertEquals(emptyList<Pair<String, LocalDate>>(), plano(r))
        assertEquals(0, r.sobraVencida.compareTo(v("5000")))
    }

    @Test
    fun `ja equalizado nao gera nada`() {
        val r = planejarEqualizacao(parcelas("5000" to d(30), "5000" to d(60)),
            listOf(TituloMantido(d(30), v("5000")), TituloMantido(d(60), v("5000"))), hoje)
        assertEquals(emptyList<Pair<String, LocalDate>>(), plano(r))
        assertEquals(0, r.sobraVencida.signum())
    }
}
