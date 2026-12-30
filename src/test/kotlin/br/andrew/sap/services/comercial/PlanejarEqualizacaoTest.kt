package br.andrew.sap.services.comercial

import br.andrew.sap.model.payment.PaymentDueDates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.random.Random

/** Exemplos da task "Criar funcao para equalizar titulos financeiros", com a regra "completar cada parcela". */
class PlanejarEqualizacaoTest {
    private val hoje = LocalDate.of(2026, 12, 17)
    private fun d(dias: Long) = hoje.plusDays(dias)
    private fun v(s: String) = BigDecimal(s)
    private fun parcelas(vararg p: Pair<String, LocalDate>) = p.map { PaymentDueDates(v(it.first), it.second) }
    private fun equalizar(originais: List<PaymentDueDates>, mantidos: List<TituloMantido>) = planejarEqualizacao(originais, mantidos, hoje)
    private fun plano(p: List<ParcelaEqualizacao>) = p.map { it.valor.stripTrailingZeros().toPlainString() to it.vencimento }

    @Test
    fun `contrato de 10 mil com 9 mil pagos gera 1 mil`() {
        val r = equalizar(parcelas("10000" to d(30)), listOf(TituloMantido(d(30), v("9000"))))
        assertEquals(listOf("1000" to d(30)), plano(r))
    }

    @Test
    fun `tres parcelas com 5 mil e 3 mil completam a segunda e geram a terceira`() {
        val r = equalizar(parcelas("5000" to d(30), "5000" to d(60), "5000" to d(90)),
            listOf(TituloMantido(d(30), v("5000")), TituloMantido(d(62), v("3000"))))
        assertEquals(listOf("2000" to d(62), "5000" to d(90)), plano(r))
    }

    @Test
    fun `contrato a vista vencido mantem o vencimento original`() {
        assertEquals(listOf("5000" to d(-37)), plano(equalizar(parcelas("5000" to d(-37)), listOf())))
    }

    @Test
    fun `tres parcelas com uma ou duas vencidas ficam cada uma na sua data`() {
        val uma = parcelas("5000" to d(-10), "5000" to d(20), "5000" to d(50))
        assertEquals(listOf("5000" to d(-10), "5000" to d(20), "5000" to d(50)), plano(equalizar(uma, listOf())))
        val duas = parcelas("5000" to d(-40), "5000" to d(-10), "5000" to d(20))
        assertEquals(listOf("5000" to d(-40), "5000" to d(-10), "5000" to d(20)), plano(equalizar(duas, listOf())))
    }

    @Test
    fun `falta de parcela vencida paga em parte fica na data do titulo dela`() {
        val r = equalizar(parcelas("5000" to d(-10), "5000" to d(20)), listOf(TituloMantido(d(-10), v("4000"))))
        assertEquals(listOf("1000" to d(-10), "5000" to d(20)), plano(r))
        // o titulo mantido tem outra data: vale a dele, como nas parcelas a vencer
        val s = equalizar(parcelas("5000" to d(-10), "5000" to d(20)), listOf(TituloMantido(d(-8), v("4000"))))
        assertEquals(listOf("1000" to d(-8), "5000" to d(20)), plano(s))
    }

    /** O "Gerar adiantamentos" continua passando a falta vencida para a parcela seguinte; a que sobra no fim nao vira parcela. */
    @Test
    fun `calculo do Gerar adiantamentos ainda transporta a parcela vencida`() {
        val r = planejarComplementos(parcelas("5000" to d(-10), "5000" to d(20)), listOf(TituloMantido(d(-10), v("4000"))), hoje, true)
        assertEquals(listOf("6000" to d(20)), plano(r))
        assertEquals(emptyList<Pair<String, LocalDate>>(), plano(planejarComplementos(parcelas("5000" to d(-10)), listOf(), hoje, true)))
        assertEquals(listOf("5000" to d(0)), plano(planejarComplementos(parcelas("5000" to d(0)), listOf(), hoje, true)))
    }

    @Test
    fun `parcela com titulo acima do valor abate da seguinte`() {
        val r = equalizar(parcelas("5000" to d(30), "5000" to d(60)), listOf(TituloMantido(d(30), v("6000"))))
        assertEquals(listOf("4000" to d(60)), plano(r))
    }

    @Test
    fun `excesso no fim abate das parcelas novas e nunca passa do total`() {
        val r = equalizar(parcelas("5000" to d(30), "5000" to d(60)), listOf(TituloMantido(d(60), v("7000"))))
        assertEquals(listOf("3000" to d(30)), plano(r))
    }

    @Test
    fun `excesso abate tambem das parcelas vencidas`() {
        val seguinte = equalizar(parcelas("5000" to d(-40), "5000" to d(-10)), listOf(TituloMantido(d(-40), v("6000"))))
        assertEquals(listOf("4000" to d(-10)), plano(seguinte))
        val noFim = equalizar(parcelas("5000" to d(-40), "5000" to d(-10)), listOf(TituloMantido(d(-10), v("7000"))))
        assertEquals(listOf("3000" to d(-40)), plano(noFim))
    }

    @Test
    fun `tudo vencido com a primeira paga emite a segunda na data dela`() {
        val r = equalizar(parcelas("5000" to d(-40), "5000" to d(-10)), listOf(TituloMantido(d(-40), v("5000"))))
        assertEquals(listOf("5000" to d(-10)), plano(r))
    }

    @Test
    fun `ja equalizado nao gera nada`() {
        val r = equalizar(parcelas("5000" to d(30), "5000" to d(60)),
            listOf(TituloMantido(d(30), v("5000")), TituloMantido(d(60), v("5000"))))
        assertEquals(emptyList<Pair<String, LocalDate>>(), plano(r))
    }

    @Test
    fun `falta de ate dez centavos nao vira titulo`() {
        assertEquals(listOf<ParcelaEqualizacao>(),
            equalizar(parcelas("5000" to d(30)), listOf(TituloMantido(d(30), v("4999.90")))))
        // a falta de centavos de uma parcela entra na proxima que ja teria titulo novo
        val r = equalizar(parcelas("5000" to d(30), "5000" to d(60)), listOf(TituloMantido(d(30), v("4999.95"))))
        assertEquals(0, v("5000.05").compareTo(r.single().valor))
        // a mesma folga numa parcela vencida: os centavos passam para a seguinte
        val t = equalizar(parcelas("5000" to d(-30), "5000" to d(-1)), listOf(TituloMantido(d(-30), v("4999.95"))))
        assertEquals(listOf("5000.05" to d(-1)), plano(t))
        // abatimento que deixaria um titulo de centavos: ele some
        val s = equalizar(parcelas("5000" to d(30), "5000" to d(60)), listOf(TituloMantido(d(60), v("9999.95"))))
        assertEquals(listOf<ParcelaEqualizacao>(), s)
    }

    @Test
    fun `titulo que junta parcelas cobre as anteriores e nenhuma nasce vencida de novo`() {
        val r = equalizar(parcelas("1000" to d(-50), "1000" to d(-20), "1000" to d(11)), listOf(TituloMantido(d(-20), v("2000"))))
        assertEquals(listOf("1000" to d(11)), plano(r))
    }

    @Test
    fun `excesso cobre varias parcelas anteriores da mais antiga para a mais nova`() {
        val quatro = parcelas("1000" to d(-80), "1000" to d(-50), "1000" to d(-20), "1000" to d(11))
        assertEquals(listOf("1000" to d(11)), plano(equalizar(quatro, listOf(TituloMantido(d(-20), v("3000"))))))
        assertEquals(listOf("500" to d(-50), "1000" to d(11)), plano(equalizar(quatro, listOf(TituloMantido(d(-20), v("2500"))))))
        assertEquals(listOf("200" to d(-80), "1000" to d(-50), "1000" to d(11)), plano(equalizar(quatro, listOf(TituloMantido(d(-20), v("1800"))))))
    }

    @Test
    fun `so o que sobra do excesso vai para a parcela seguinte`() {
        val r = equalizar(parcelas("1000" to d(-50), "1000" to d(-20), "1000" to d(11)), listOf(TituloMantido(d(-20), v("2300"))))
        assertEquals(listOf("700" to d(11)), plano(r))
    }

    @Test
    fun `excesso dos dois lados de uma parcela descoberta`() {
        val quatro = parcelas("1000" to d(-80), "1000" to d(-50), "1000" to d(-20), "1000" to d(11))
        val r = equalizar(quatro, listOf(TituloMantido(d(-80), v("1300")), TituloMantido(d(-20), v("1500"))))
        assertEquals(listOf("200" to d(-50), "1000" to d(11)), plano(r))
        val s = equalizar(quatro, listOf(TituloMantido(d(-80), v("1300")), TituloMantido(d(-20), v("1900"))))
        assertEquals(listOf("800" to d(11)), plano(s))
    }

    @Test
    fun `centavos que sobram da parcela coberta pelo excesso passam para a frente`() {
        val r = equalizar(parcelas("1000" to d(-50), "1000" to d(-20), "1000" to d(11)), listOf(TituloMantido(d(-20), v("1999.95"))))
        assertEquals(listOf("1000.05" to d(11)), plano(r))
    }

    /** Volta so para a parcela ja vencida. A vencer, o excesso segue para a frente e, no fim, abate da ultima para tras. */
    @Test
    fun `excesso nao volta para parcela a vencer`() {
        val futuras = parcelas("1000" to d(10), "1000" to d(40), "1000" to d(70))
        assertEquals(listOf("1000" to d(10)), plano(equalizar(futuras, listOf(TituloMantido(d(40), v("2000"))))))
        assertEquals(listOf("1000" to d(10), "500" to d(40)), plano(equalizar(futuras, listOf(TituloMantido(d(70), v("1500"))))))
        // vence hoje: ainda nao esta vencida
        val deHoje = parcelas("1000" to d(0), "1000" to d(30), "1000" to d(60))
        assertEquals(listOf("1000" to d(0)), plano(equalizar(deHoje, listOf(TituloMantido(d(30), v("2000"))))))
        val mistas = parcelas("1000" to d(-20), "1000" to d(10), "1000" to d(40), "1000" to d(70))
        assertEquals(listOf("1000" to d(10), "500" to d(70)), plano(equalizar(mistas, listOf(TituloMantido(d(40), v("2500"))))))
    }

    /** No "Gerar adiantamentos" o excesso nunca volta para as anteriores. */
    @Test
    fun `calculo do Gerar adiantamentos nao cobre parcelas anteriores`() {
        // a de 10 dias atras ainda tem o titulo dela a vencer: nao e transportada
        val tres = parcelas("1000" to d(-10), "1000" to d(40), "1000" to d(70))
        val mantidos = listOf(TituloMantido(d(5), v("400")), TituloMantido(d(40), v("1600")))
        assertEquals(listOf("600" to d(5), "400" to d(70)), plano(planejarComplementos(tres, mantidos, hoje, true)))
        assertEquals(listOf("1000" to d(70)), plano(equalizar(tres, mantidos)))
    }

    @Test
    fun `em qualquer combinacao o total fecha, o que ja esta coberto nao sai de novo e a segunda equalizacao nao propoe nada`() {
        val sorteio = Random(20261230)
        repeat(20_000) { caso ->
            fun valor(ate: Int) = BigDecimal.valueOf(sorteio.nextLong(1, ate * 100L), 2)
            var data = d(-sorteio.nextLong(0, 200))
            val originais = List(sorteio.nextInt(1, 7)) { PaymentDueDates(valor(2000), data).also { data = data.plusDays(sorteio.nextLong(1, 45)) } }
            val mantidos = List(sorteio.nextInt(0, 5)) {
                val p = originais.random(sorteio)
                val quanto = when (sorteio.nextInt(4)) {
                    0 -> p.value
                    1 -> p.value + BigDecimal.valueOf(sorteio.nextLong(1, 15), 2)
                    2 -> (p.value - BigDecimal.valueOf(sorteio.nextLong(1, 15), 2)).max(BigDecimal("0.01"))
                    else -> valor(4000)
                }
                TituloMantido(p.dueDate.plusDays(sorteio.nextLong(-3, 4)), quanto)
            }
            val novas = equalizar(originais, mantidos)
            val texto = "caso $caso: $originais $mantidos -> $novas"

            val falta = originais.sumOf { it.value } - mantidos.sumOf { it.valor } - novas.sumOf { it.valor }
            assertTrue(falta <= RESIDUO_ABSORVIDO && (novas.isEmpty() || falta.signum() >= 0), texto)
            assertTrue(novas.all { it.valor > RESIDUO_ABSORVIDO }, texto)

            val porParcela = mantidos.groupBy { t ->
                originais.indices.minWith(compareBy({ Math.abs(java.time.temporal.ChronoUnit.DAYS.between(originais[it].dueDate, t.vencimento)) }, { it }))
            }.mapValues { (_, t) -> t.sumOf { it.valor } }
            var acumulado = BigDecimal.ZERO
            originais.forEachIndexed { i, p ->
                val mantido = porParcela[i] ?: BigDecimal.ZERO
                acumulado += mantido - p.value
                if (mantido >= p.value) assertTrue(novas.none { it.parcela == i + 1 }, "parcela ${i + 1} coberta, $texto")
                if (acumulado.signum() >= 0) assertTrue(novas.none { it.parcela <= i + 1 && originais[it.parcela - 1].dueDate.isBefore(hoje) },
                    "nada vencido e devido ate a parcela ${i + 1}, $texto")
            }

            assertEquals(listOf<ParcelaEqualizacao>(),
                equalizar(originais, mantidos + novas.map { TituloMantido(it.vencimento, it.valor) }), texto)
        }
    }
}
