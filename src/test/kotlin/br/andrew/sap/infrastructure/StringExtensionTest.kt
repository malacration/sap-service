package br.andrew.sap.infrastructure

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StringExtensionTest {
    @Test
    fun `corte nao deixa surrogate pela metade`() {
        assertEquals("ab", "ab🚚".takeSemCortarSurrogate(3))
        assertEquals("ab🚚", "ab🚚".takeSemCortarSurrogate(4))
        assertEquals("ab🚚", "ab🚚c".takeSemCortarSurrogate(4))
        assertEquals("abc", "abc".takeSemCortarSurrogate(10))
        assertEquals("", "abc".takeSemCortarSurrogate(-1))
        assertEquals("", "🚚".takeSemCortarSurrogate(1))
    }
}
