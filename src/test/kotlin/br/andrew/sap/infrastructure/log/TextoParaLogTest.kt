package br.andrew.sap.infrastructure.log

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TextoParaLogTest {
    @Test
    fun `normal text does not change`() {
        listOf("contas-receber.sql", "lançamentos de março (2).csv", "retirada:690:chave-0001", "").forEach { assertEquals(it, it.paraLog()) }
        assertNull((null as String?).paraLog())
    }

    @Test
    fun `forged line stays on the same line`() {
        assertEquals("a.csv  ERROR falso", "a.csv\r\nERROR falso".paraLog())
        assertEquals("a[31mbcde", "a\u001B[31mb\u0000c\u0085d\u2028\u2029e".paraLog())
    }

    @Test
    fun `long text is cut without breaking an emoji`() {
        assertEquals(200, "x".repeat(5000).paraLog()!!.length)
        assertEquals("ab", "ab\uD83D\uDE00".paraLog(3))
    }
}
