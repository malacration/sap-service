package br.andrew.sap.services.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.security.MessageDigest

class TravaOtpServiceTest {

    private val otp = TravaOtpService("segredo", 120, 6)

    private fun sha(input: String) = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        .joinToString("") { "%02X".format(it.toInt() and 0xFF) }.substring(0, 6)

    /** Sem vinculo a formula tem que continuar identica a da fnValidaOtpBypass (HANA). */
    @Test
    fun `formula sem vinculo nao mudou`() {
        assertEquals(sha("segredo|1000|CUSTO"), otp.gerar(" custo ", 1000))
    }

    @Test
    fun `vinculo entra na formula e muda o codigo`() {
        assertEquals(sha("segredo|1000|FRETE_TROCA|658"), otp.gerar("FRETE_TROCA", 1000, "658"))
        assertNotEquals(otp.gerar("FRETE_TROCA", 1000, "658"), otp.gerar("FRETE_TROCA", 1000, "517"))
        assertNotEquals(otp.gerar("FRETE_TROCA", 1000), otp.gerar("FRETE_TROCA", 1000, "658"))
    }

    @Test
    fun `janela do codigo aceita a atual e a anterior`() {
        val epoch = 120L * 1000 + 5
        assertEquals(1000L, otp.janelaDoCodigo("X", otp.gerar("X", 1000, "1").lowercase(), "1", epoch))
        assertEquals(999L, otp.janelaDoCodigo("X", otp.gerar("X", 999, "1"), "1", epoch))
        assertNull(otp.janelaDoCodigo("X", otp.gerar("X", 998, "1"), "1", epoch))
        assertNull(otp.janelaDoCodigo("X", otp.gerar("X", 1000, "2"), "1", epoch))
        assertNull(otp.janelaDoCodigo("X", "", "1", epoch))
    }
}
