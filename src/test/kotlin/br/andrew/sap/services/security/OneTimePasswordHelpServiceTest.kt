package br.andrew.sap.services.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Date

class OneTimePasswordHelpServiceTest {
    @Test
    fun `code keeps six digits, with leading zeros`() {
        val gerador = OneTimePasswordHelpService().createRandomOneTimePassword()
        val codigos = List(2000) { OneTimePassword(gerador.get(), Date()).codigo }
        assertTrue(codigos.all { it.matches(Regex("[0-9]{6}")) })
        assertTrue(codigos.any { it.startsWith("0") })
        (0 until 6).forEach { posicao -> assertEquals(10, codigos.map { it[posicao] }.toSet().size) }
    }
}
