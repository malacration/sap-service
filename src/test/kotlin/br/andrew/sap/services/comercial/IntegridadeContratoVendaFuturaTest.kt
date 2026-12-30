package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

/** Formatos conferidos em HMG (contratos 627, 666 e 669, somente leitura). */
class IntegridadeContratoVendaFuturaTest {
    private fun v(s: String) = BigDecimal(s)

    private fun nota(id: Int, total: String, devolvido: String = "0", apropriado: String = "0", debito: String = "0", credito: String = "0",
                     devolucoes: Int = if (v(devolvido).signum() > 0) 1 else 0, estornos: Int = devolucoes,
                     apropriacoes: Int = if (v(apropriado).signum() > 0) 1 else 0, reclassificacoes: Int = 1) =
        NotaIntegridade(id, "$id", v(total), v(devolvido), devolucoes, v(apropriado), apropriacoes, reclassificacoes, estornos, v(debito), v(credito))

    private fun adt(total: String, apropriado: String = "0", devolvido: Int = 0, status: String = "C") =
        AdiantamentoContrato(1, 1, "2026-12-01", v(total), "N", status, v(total), v(apropriado), devolvido)

    private fun avaliar(notas: List<NotaIntegridade>, adts: List<AdiantamentoContrato>, lista: Set<Int> = setOf()) =
        IntegridadeContratoVendaFutura.avaliar(notas, adts, 1, v("1.00")) { it in lista }

    private val pendente = nota(1, "24870", devolvido = "8538.70", debito = "24870", credito = "8538.70")
    private val fechada = nota(2, "1250", devolvido = "375", apropriado = "875")

    @Test
    fun `saldo da devolucao coberto deixa o contrato integro`() {
        assertEquals(listOf<String>(), avaliar(listOf(pendente, fechada), listOf(adt("17206.30", "875"))))
    }

    @Test
    fun `duas notas pendentes do contrato nao travam uma a outra se os adiantamentos cobrem as duas`() {
        val outra = nota(3, "100", debito = "100")
        assertEquals(listOf<String>(), avaliar(listOf(pendente, outra), listOf(adt("16431.30"))))
        assertTrue(avaliar(listOf(pendente, outra), listOf(adt("16431.29"))).single().contains("não cobrem"))
    }

    @Test
    fun `devolucao total so falta conciliar`() {
        assertEquals(listOf<String>(), avaliar(listOf(nota(1, "9015", devolvido = "9015", debito = "9015", credito = "9015")), listOf()))
    }

    @Test
    fun `centavos devolvidos a mais nao travam o contrato, acima da tolerancia sim`() {
        assertEquals(listOf<String>(), avaliar(listOf(nota(1, "5553.33", devolvido = "5553.34", devolucoes = 2)), listOf()))
        assertTrue(avaliar(listOf(nota(1, "5553.33", devolvido = "5553.44", devolucoes = 2)), listOf()).single().contains("acima do total"))
    }

    @Test
    fun `apropriacao ja gravada e ainda nao conciliada pode terminar`() {
        assertEquals(listOf<String>(), avaliar(
            listOf(nota(1, "1250", devolvido = "375", apropriado = "875", debito = "1250", credito = "1250")), listOf(adt("875", "875"))))
    }

    @Test
    fun `qualquer perna solta no contrato impede`() {
        val adts = listOf(adt("50000", "1250"))
        fun so(outra: NotaIntegridade) = avaliar(listOf(pendente, outra), adts).joinToString()
        assertTrue(so(nota(2, "1250", devolvido = "375", apropriado = "1250")).contains("para um líquido"))
        assertTrue(so(nota(2, "625", apropriado = "1250", apropriacoes = 2)).contains("2 vezes"))
        assertTrue(so(nota(2, "1250", apropriado = "1250", reclassificacoes = 0)).contains("0 reclassificações"))
        assertTrue(so(nota(2, "1250", devolvido = "375", apropriado = "1250", estornos = 0)).contains("0 estornos"))
        assertTrue(so(nota(2, "1250", apropriado = "1250", debito = "10")).contains("não fecham"))
    }

    @Test
    fun `outra nota pendente que esta na lista de correcao impede`() {
        val outra = nota(3, "100", debito = "100")
        assertTrue(avaliar(listOf(pendente, outra), listOf(adt("50000")), setOf(3)).single().contains("Correção de pendências"))
    }

    @Test
    fun `adiantamento incoerente impede`() {
        assertTrue(avaliar(listOf(pendente, fechada), listOf(adt("875", "875", devolvido = 1), adt("20000"))).joinToString().contains("devolvido com valor"))
        assertTrue(avaliar(listOf(pendente), listOf(adt("50000", "10"))).joinToString().contains("sacados"))
        // adiantamento ainda nao pago nao cobre nada
        assertTrue(avaliar(listOf(pendente), listOf(adt("50000", status = "O"))).single().contains("não cobrem"))
    }

    @Test
    fun `baixa com spread de centavos continua integra`() {
        assertEquals(listOf<String>(), avaliar(listOf(pendente, nota(2, "1600.01", apropriado = "1600")), listOf(adt("50000", "1600"))))
    }

    /** Producao, contrato 22: a apropriacao 54604 voltou inteira na ORIN 2100 (RIN9); a 57870 e da NF 55295, com o vinculo errado. */
    @Test
    fun `apropriacao devolvida nao conta e o contrato 22 fecha depois do acerto do vinculo`() {
        val adts = listOf(adt("12600", "12600"))
        fun contrato22(nota53787: NotaIntegridade, nota55295: NotaIntegridade) = avaliar(listOf(nota(1, "5040", apropriado = "5040"), nota53787, nota55295), adts)
        assertEquals(listOf<String>(), contrato22(nota(2, "3780", apropriado = "3780"), nota(3, "3780", apropriado = "3780")))
        // hoje, com o vinculo errado: continua reprovado
        assertTrue(contrato22(nota(2, "3780", apropriado = "7560", apropriacoes = 2), nota(3, "3780")).joinToString().contains("2 vezes"))
    }

    @Test
    fun `SQL desconta da apropriacao o saque devolvido e mantem as partidas dela`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/integridade-contrato-venda-futura.sql")).replace(Regex("\\s+"), " ")
        assertTrue("INNER JOIN RIN9 r ON r.\"DocEntry\" = o.\"DocEntry\"" in sql)
        assertTrue("d.\"CANCELED\" = 'N' INNER JOIN apropriacao a ON a.\"DocEntry\" = b.\"BaseEntry\" WHERE b.\"BaseType\" = 13" in sql)
        assertTrue("WHERE a.\"Valor\" - COALESCE(v.\"Valor\", 0) > 0" in sql)
        assertTrue("SELECT 'APROPRIACAO', a.\"Nota\", a.\"TransId\" FROM apropriacao a UNION" in sql)
    }
}
