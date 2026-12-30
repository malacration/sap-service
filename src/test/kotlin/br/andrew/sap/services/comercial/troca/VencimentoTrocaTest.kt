package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.security.liberacao.Liberacao
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

/** O boleto novo da troca tem pelo menos 5 dias; boleto vencido so e renovado com liberacao. */
class VencimentoTrocaTest {

    private val hoje = LocalDate.of(2026, 12, 16)
    private fun lib(vencimento: String?) = Liberacao(658, "V1", "INADIMPLENCIA_CONTRATO", "TROCA", "a", "b", "L", "L", null, vencimento)

    @Test
    fun `vencimento futuro e mantido, sem liberacao`() {
        val v = VencimentoTroca.decidir(LocalDate.of(2027, 1, 26), hoje, null)
        assertEquals(LocalDate.of(2027, 1, 26), v.data)
        assertNull(v.original)
        assertFalse(v.exigeLiberacao)
    }

    @Test
    fun `vencimento em menos de 5 dias passa para hoje + 5, sem liberacao`() {
        (0L..5L).forEach { dias ->
            val v = VencimentoTroca.decidir(hoje.plusDays(dias), hoje, null)
            assertEquals(LocalDate.of(2026, 12, 21), v.data, "original em $dias dias")
            assertNull(v.original)
            assertFalse(v.exigeLiberacao)
        }
        assertEquals(LocalDate.of(2026, 12, 22), VencimentoTroca.decidir(hoje.plusDays(6), hoje, null).data)
    }

    @Test
    fun `data digitada na liberacao fica como veio, mesmo hoje`() {
        assertEquals(hoje, VencimentoTroca.decidir(LocalDate.of(2026, 12, 6), hoje, lib("2026-12-16")).data)
    }

    @Test
    fun `contrato 517 - boleto vencido em 06-12 nao vira hoje + 5, exige liberacao`() {
        val v = VencimentoTroca.decidir(LocalDate.of(2026, 12, 6), hoje, null)
        assertNull(v.data)
        assertTrue(v.exigeLiberacao)
        assertNotNull(v.aviso)
    }

    @Test
    fun `liberacao com novo vencimento usa o novo e guarda o original`() {
        val v = VencimentoTroca.decidir(LocalDate.of(2026, 12, 6), hoje, lib("2026-12-30"))
        assertEquals(LocalDate.of(2026, 12, 30), v.data)
        assertEquals(LocalDate.of(2026, 12, 6), v.original)
    }

    @Test
    fun `liberacao sem novo vencimento com boleto vencido e erro`() {
        val v = VencimentoTroca.decidir(LocalDate.of(2026, 12, 6), hoje, lib(null))
        assertNull(v.data)
        assertTrue(v.erro!!.contains("novo vencimento"))
    }

    @Test
    fun `data digitada vale tambem para vencimento em dia, para mais ou para menos, e o aviso mostra as duas`() {
        listOf("2027-03-30" to "30/03/2027", "2026-12-17" to "17/12/2026").forEach { (digitada, br) ->
            val v = VencimentoTroca.decidir(LocalDate.of(2027, 1, 30), hoje, lib(digitada))
            assertEquals(LocalDate.parse(digitada), v.data)
            assertNull(v.original, "em dia: a inadimplencia conta pela data liberada")
            assertTrue(v.exigeLiberacao)
            assertTrue(br in v.aviso!! && "30/01/2027" in v.aviso!!, v.aviso)
        }
        // liberacao sem data: vale a regra do sistema
        assertEquals(LocalDate.of(2027, 1, 30), VencimentoTroca.decidir(LocalDate.of(2027, 1, 30), hoje, lib(null)).data)
    }
}
