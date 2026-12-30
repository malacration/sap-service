package br.andrew.sap.services.comercial.devolucao.v2

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

/** Valores do spike em HMG: NF 75656 de R$ 1.250, devolucao parcial de R$ 375. */
class ConciliacaoRedutoraDevolucaoTest {

    private fun d(origem: String, transId: Int, valor: String, linha: Int = 0) =
        PartidaRedutora(origem, transId, linha, "C1", BigDecimal(valor), BigDecimal.ZERO)
    private fun c(origem: String, transId: Int, valor: String, linha: Int = 0, op: String? = null) =
        PartidaRedutora(origem, transId, linha, "C1", BigDecimal.ZERO, BigDecimal(valor), operacao = op)

    @Test
    fun `nada em aberto`() {
        assertEquals(AcaoRedutora.Nada, ConciliacaoRedutoraDevolucao.montar(listOf(), BigDecimal("875")))
    }

    @Test
    fun `devolucao total fecha VFET com os VFDV`() {
        val acao = ConciliacaoRedutoraDevolucao.montar(listOf(d("VFET", 1, "1250", 1), c("VFDV", 2, "375"), c("VFDV", 3, "875")), BigDecimal.ZERO)
        acao as AcaoRedutora.Fechar
        assertFalse(acao.comApropriacao)
        assertEquals(2, acao.creditos.size)
    }

    @Test
    fun `parcial pede reapropriacao do saldo exato`() {
        val acao = ConciliacaoRedutoraDevolucao.montar(listOf(d("VFET", 1, "1250", 1), c("VFDV", 2, "375")), BigDecimal("875.00"))
        acao as AcaoRedutora.Reapropriar
        assertEquals(BigDecimal("875.00"), acao.valor)
    }

    @Test
    fun `extras e estornos se anulam`() {
        val partidas = listOf(d("VFET", 1, "1250", 1), c("VFDV", 2, "375"), d("SOBRA", 4, "0.05"), c("ESTORNO", 5, "0.05"),
            c("SPREAD", 6, "0.01", 1), d("ESTORNO", 7, "0.01"))
        val acao = ConciliacaoRedutoraDevolucao.montar(partidas, BigDecimal("875"))
        acao as AcaoRedutora.Reapropriar
        assertEquals(3, acao.debitos.size)
        assertEquals(3, acao.creditos.size)
    }

    @Test
    fun `nova tentativa com a reapropriacao ja gravada so concilia e marca VFEC`() {
        val acao = ConciliacaoRedutoraDevolucao.montar(listOf(d("VFET", 1, "1250", 1), c("VFDV", 2, "375"), c("APROPRIACAO", 9, "875", op = "op")), BigDecimal("875"))
        acao as AcaoRedutora.Fechar
        assertTrue(acao.comApropriacao)
    }

    @Test
    fun `saldo diferente para`() {
        assertThrows<IllegalStateException> {
            ConciliacaoRedutoraDevolucao.montar(listOf(d("VFET", 1, "1250", 1), c("VFDV", 2, "375")), BigDecimal("874.99"))
        }
        // devolucao total com VFDV faltando (legado)
        assertThrows<IllegalStateException> {
            ConciliacaoRedutoraDevolucao.montar(listOf(d("VFET", 1, "30217.76", 1)), BigDecimal.ZERO)
        }
    }

    @Test
    fun `apropriacao a mais com saldo errado para`() {
        assertThrows<IllegalStateException> {
            ConciliacaoRedutoraDevolucao.montar(listOf(d("VFET", 1, "1250", 1), c("VFDV", 2, "375"), c("APROPRIACAO", 9, "800")), BigDecimal("875"))
        }
    }

    @Test
    fun `lado errado para`() {
        assertThrows<IllegalStateException> {
            ConciliacaoRedutoraDevolucao.montar(listOf(c("VFET", 1, "1250", 1)), BigDecimal("1250"))
        }
        assertThrows<IllegalStateException> {
            ConciliacaoRedutoraDevolucao.montar(listOf(d("VFET", 1, "1250", 1), d("VFDV", 2, "375")), BigDecimal("875"))
        }
        assertThrows<IllegalStateException> {
            ConciliacaoRedutoraDevolucao.montar(listOf(d("OUTRO", 1, "1")), BigDecimal("1"))
        }
    }

    @Test
    fun `centavos que faltam depois de devolver tudo vao para a perda, e a perda gravada fecha`() {
        val abertas = listOf(d("VFET", 1, "5553.33", 1), c("VFDV", 2, "2776.66"), c("VFDV", 3, "2776.66"))
        assertEquals(AcaoRedutora.Absorver(BigDecimal("0.01")), ConciliacaoRedutoraDevolucao.montar(abertas, BigDecimal("0.01")))
        assertTrue(ConciliacaoRedutoraDevolucao.montar(listOf(d("VFET", 1, "100.11", 1), c("VFDV", 2, "100.00")), BigDecimal("0.11")) is AcaoRedutora.Reapropriar)
        val fechar = ConciliacaoRedutoraDevolucao.montar(abertas + c("SPREAD", 9, "0.01"), BigDecimal("0.01")) as AcaoRedutora.Fechar
        assertFalse(fechar.comApropriacao)
    }
}
