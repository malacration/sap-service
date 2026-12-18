package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.base.Installment
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime

class VerificacaoPixAdiantamentoTest {
    private val agora = OffsetDateTime.parse("2026-12-16T12:00:00-04:00")
    private fun parcela(ref: String?, expira: String?) = Installment(null, 100.0).also {
        it.U_pix_reference = ref
        it.U_pix_consultar_ate = expira
    }

    @Test
    fun `sem referencia ou com expiracao anterior nao bloqueia`() {
        assertFalse(temPixPotencialmenteValido(listOf(parcela(null, null), parcela("ref", "2026-12-16T11:59:59-04:00")), agora))
    }

    @Test
    fun `referencia com prazo vigente ou desconhecido bloqueia`() {
        assertTrue(temPixPotencialmenteValido(listOf(parcela("ref", "2026-12-16T12:00:00-04:00")), agora))
        assertTrue(temPixPotencialmenteValido(listOf(parcela("ref", "invalido")), agora))
        assertTrue(temPixPotencialmenteValido(listOf(parcela("ref", null)), agora))
    }
}
