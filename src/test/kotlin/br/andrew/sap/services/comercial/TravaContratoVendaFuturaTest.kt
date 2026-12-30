package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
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
    private val trava = TravaContratoVendaFutura(redis, true)

    @Test
    fun `sem redis e sem autorizacao explicita nao executa operacoes`() {
        val segura = TravaContratoVendaFutura(redis)
        assertThrows<IllegalStateException> { segura.ocupado(1) }
        assertThrows<IllegalStateException> { segura.executar(1) { error("must not run") } }
        assertThrows<IllegalStateException> { segura.executarAdiantamentos(listOf(3)) { error("must not run") } }
    }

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

    @Test
    fun `travas nunca esperam - troca, vinculo e devolver cruzados falham na hora em vez de travar`() {
        val segurando = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        // a link on contract 1 holds the contract and advance 7 (contract -> advances order)
        val vinculo = Thread {
            trava.executar(1) { trava.executarAdiantamentos(listOf(7)) { segurando.countDown(); soltar.await() } }
        }.also { it.start() }
        segurando.await()
        assertTimeoutPreemptively(Duration.ofSeconds(2)) {
            // troca on the same contract: contract lock only
            assertThrows<ContratoOcupadoException> { trava.executar(1) { "troca" } }
            // link on another contract reaching the same advance
            assertThrows<ContratoOcupadoException> { trava.executar(2) { trava.executarAdiantamentos(listOf(3, 7)) { "vinculo" } } }
            // what it took (contract 2, advance 3) was released at once
            assertEquals("livre", trava.executar(2) { trava.executarAdiantamentos(listOf(3)) { "livre" } })
        }
        soltar.countDown()
        vinculo.join(2000)
        assertEquals("ok", trava.executar(1) { trava.executarAdiantamentos(listOf(7)) { "ok" } })
    }

    @Test
    fun `soltar a trava anota o contrato como alterado, tambem quando a operacao falha`() {
        val minuto = Duration.ofMinutes(1)
        assertEquals(false, trava.alteradoNosUltimos(1, minuto))
        assertThrows<IllegalArgumentException> { trava.executar(1) { throw IllegalArgumentException() } }
        assertEquals(true, trava.alteradoNosUltimos(1, minuto))
        assertEquals(true, trava.alteradoNosUltimos(TravaContratoVendaFutura.QUALQUER_CONTRATO, minuto))
        assertEquals(false, trava.alteradoNosUltimos(2, minuto))
        Thread.sleep(20)
        assertEquals(false, trava.alteradoNosUltimos(1, Duration.ofMillis(5)))
        trava.executarAdiantamentos(listOf(2)) { }
        assertEquals(false, trava.alteradoNosUltimos(2, minuto))
    }

    @Test
    fun `a gravacao feita em outra instancia chega pelo redis, e redis fora do ar conta como alterado`() {
        val template = mock(StringRedisTemplate::class.java)
        whenever(redis.ifAvailable).thenReturn(template)
        fun falta(ms: Long) { whenever(template.getExpire("vf:contrato-alterado:1", java.util.concurrent.TimeUnit.MILLISECONDS)).thenReturn(ms) }
        falta(-2)   // a chave nao existe
        assertEquals(false, trava.alteradoNosUltimos(1, Duration.ofSeconds(10)))
        falta(300_000 - 4_000)   // gravado ha 4 s
        assertEquals(true, trava.alteradoNosUltimos(1, Duration.ofSeconds(10)))
        assertEquals(false, trava.alteradoNosUltimos(1, Duration.ofSeconds(2)))
        // gravado ha 1 s quando perguntou, e o Redis so respondeu 1 s depois: a idade que ele da ja e de 2 s
        whenever(template.getExpire("vf:contrato-alterado:1", java.util.concurrent.TimeUnit.MILLISECONDS)).thenAnswer { Thread.sleep(1000); 300_000L - 2_000 }
        assertEquals(true, trava.alteradoNosUltimos(1, Duration.ofMillis(1100)))
        org.mockito.kotlin.doThrow(IllegalStateException("redis fora")).whenever(template).getExpire(any<String>(), any())
        assertEquals(true, trava.alteradoNosUltimos(1, Duration.ofSeconds(2)))
        trava.marcarAlterado(1)   // nao derruba quem gravou
    }
}
