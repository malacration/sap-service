package br.andrew.sap.services.comercial.troca

import br.andrew.sap.model.self.vendafutura.CampoNovoVendaFutura
import br.andrew.sap.model.self.vendafutura.CamposNovosVendaFutura
import br.andrew.sap.services.security.liberacao.Liberacao
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

/** A troca nunca renova vencimento para hoje + 5 (Document.calcularDataDeVencimento). */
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
    fun `vencimento de hoje e mantido`() {
        assertEquals(hoje, VencimentoTroca.decidir(hoje, hoje, null).data)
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
    fun `sem U_vencimento_original confirmado, renegociar boleto vencido e recusado`() {
        try {
            CamposNovosVendaFutura.exigirConfirmacao()
            val v = VencimentoTroca.decidir(LocalDate.of(2026, 12, 6), hoje, lib("2027-01-15"))
            assertNull(v.data, "nao emite boleto novo sem guardar o original")
            assertEquals(LocalDate.of(2026, 12, 6), v.original)
            assertTrue(v.exigeLiberacao)
            assertTrue(v.erro!!.contains("U_vencimento_original"), v.erro)

            val futuro = VencimentoTroca.decidir(LocalDate.of(2027, 1, 26), hoje, lib("2027-02-10"))
            assertEquals(LocalDate.of(2027, 2, 10), futuro.data, "boleto nao vencido nao precisa do campo")

            CamposNovosVendaFutura.ativar(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL)
            val ok = VencimentoTroca.decidir(LocalDate.of(2026, 12, 6), hoje, lib("2027-01-15"))
            assertEquals(LocalDate.of(2027, 1, 15), ok.data)
            assertEquals(LocalDate.of(2026, 12, 6), ok.original)
        } finally {
            CamposNovosVendaFutura.reiniciar()
        }
    }
}
