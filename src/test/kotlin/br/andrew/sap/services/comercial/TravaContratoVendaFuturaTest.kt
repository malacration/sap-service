package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import java.time.Duration

class TravaContratoVendaFuturaTest {
    @Suppress("UNCHECKED_CAST")
    private val redis = mock(ObjectProvider::class.java) as ObjectProvider<StringRedisTemplate>
    private val trava = TravaContratoVendaFutura(redis)

    @Test
    fun `exclui operacao simultanea no mesmo contrato e libera mesmo com erro`() {
        assertThrows<IllegalStateException> {
            trava.executar(1) { verificar ->
                verificar()
                assertEquals("ok", trava.executar(2) { "ok" })
                trava.executar(1) { "nao deve executar" }
            }
        }
        assertEquals("livre", trava.executar(1) { "livre" })
    }

    @Test
    fun `redis ocupado impede a execucao`() {
        val template = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val operations = mock(ValueOperations::class.java) as ValueOperations<String, String>
        whenever(redis.ifAvailable).thenReturn(template)
        whenever(template.opsForValue()).thenReturn(operations)
        whenever(operations.setIfAbsent(any<String>(), any<String>(), any<Duration>())).thenReturn(false)
        assertThrows<IllegalStateException> { trava.executar(1) { error("must not run") } }
    }

    @Test
    fun `trava de adiantamentos e independente do contrato e solta o que pegou quando um ja esta ocupado`() {
        trava.executar(1) {
            trava.executarAdiantamentos(listOf(7, 3)) {
                assertThrows<ContratoOcupadoException> { trava.executar(2) { trava.executarAdiantamentos(listOf(1, 3)) { "nao" } } }
                assertEquals("livre", trava.executarAdiantamentos(listOf(1)) { "livre" })
            }
        }
        assertEquals("ok", trava.executarAdiantamentos(listOf(1, 3, 7)) { "ok" })
    }
}
