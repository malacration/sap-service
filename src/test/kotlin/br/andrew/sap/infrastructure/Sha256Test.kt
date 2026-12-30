package br.andrew.sap.infrastructure

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class Sha256Test {
    @Test
    fun `hash fixo em hexadecimal minusculo, com acento em UTF-8`() {
        assertEquals("fbae2590e37fb1d87cc629ae9c2102079d28edf92a170a690330dae128539873", sha256Hex("devolução"))
    }
}
