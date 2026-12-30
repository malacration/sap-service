package br.andrew.sap.services.security.liberacao

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * Scripts Lua do RedisLiberacaoStore contra um Redis de verdade. So roda com REDIS_TEST_HOST definido,
 * por exemplo: docker run -d -p 6390:6379 redis:7-alpine && REDIS_TEST_HOST=localhost REDIS_TEST_PORT=6390
 */
@EnabledIfEnvironmentVariable(named = "REDIS_TEST_HOST", matches = ".+")
class RedisLiberacaoStoreIT {

    private lateinit var factory: LettuceConnectionFactory
    private lateinit var template: StringRedisTemplate
    private lateinit var store: RedisLiberacaoStore

    private fun provider(t: StringRedisTemplate?): ObjectProvider<StringRedisTemplate> =
        StaticListableBeanFactory().also { f -> t?.let { f.addBean("redis", it) } }.getBeanProvider(StringRedisTemplate::class.java)

    @BeforeEach
    fun setUp() {
        factory = LettuceConnectionFactory(RedisStandaloneConfiguration(
            System.getenv("REDIS_TEST_HOST"), (System.getenv("REDIS_TEST_PORT") ?: "6379").toInt()))
        factory.afterPropertiesSet()
        factory.start()
        template = StringRedisTemplate(factory)
        template.keys("${RedisLiberacaoStore.PREFIXO}*").forEach { template.delete(it) }
        store = RedisLiberacaoStore(provider(template), JsonMapper.builder().build())
    }

    @AfterEach
    fun tearDown() {
        template.keys("${RedisLiberacaoStore.PREFIXO}*").forEach { template.delete(it) }
        factory.destroy()
    }

    private fun lib(usuario: String = "V1") = Liberacao(658, usuario, "FRETE_TROCA", "TROCA", "a", "b", "L1", "Liberador", null, null)

    @Test
    fun `emitir grava, substitui o anterior e nao aceita o mesmo codigo duas vezes`() {
        val ttl = Duration.ofMinutes(30)
        assertTrue(store.emitir("h1", lib(), ttl, 10, Duration.ofMinutes(5)))
        assertFalse(store.emitir("h2", lib(), ttl, 10, Duration.ofMinutes(5)), "mesma janela = mesmo codigo")
        assertNull(store.buscar("h2"))

        assertTrue(store.emitir("h3", lib(), ttl, 11, Duration.ofMinutes(5)))
        assertNull(store.buscar("h1"), "o anterior da mesma combinacao some")
        assertEquals("V1", store.buscar("h3")!!.usuario)
        assertTrue(template.getExpire(RedisLiberacaoStore.chaveNonce("h3"))!! in 1700..1800)
    }

    @Test
    fun `reserva tudo ou nada, consome e libera`() {
        val ttl = Duration.ofMinutes(30)
        store.emitir("h1", lib(), ttl, 1, Duration.ofMinutes(5))
        store.emitir("h2", lib("V2"), ttl, 2, Duration.ofMinutes(5))

        assertEquals(ResultadoReserva.Inexistente("hx"), store.reservar(listOf("h1", "hx"), "t1", Duration.ofMinutes(5)))
        assertNull(template.opsForValue().get(RedisLiberacaoStore.chaveReserva("h1")), "nada reservado pela metade")

        assertEquals(ResultadoReserva.Ok, store.reservar(listOf("h1", "h2"), "t1", Duration.ofMinutes(5)))
        assertEquals(ResultadoReserva.JaReservado("h2"), store.reservar(listOf("h2"), "t2", Duration.ofMinutes(5)))

        store.liberar("h2", "outro-token")
        assertNotNull(template.opsForValue().get(RedisLiberacaoStore.chaveReserva("h2")), "token errado nao libera")
        store.liberar("h2", "t1")
        assertEquals(ResultadoReserva.Ok, store.reservar(listOf("h2"), "t3", Duration.ofMinutes(5)))

        store.consumir("h1", lib(), "t1")
        assertNull(store.buscar("h1"))
        assertNull(template.opsForValue().get(RedisLiberacaoStore.chaveAtiva(658, "V1", "FRETE_TROCA")))
        assertEquals(ResultadoReserva.Inexistente("h1"), store.reservar(listOf("h1"), "t4", Duration.ofMinutes(5)))
    }

    @Test
    fun `reserva dura o que resta do nonce`() {
        store.emitir("h1", lib(), Duration.ofMinutes(30), 1, Duration.ofMinutes(5))
        assertEquals(ResultadoReserva.Ok, store.reservar(listOf("h1"), "t1", Duration.ofMinutes(5)))
        val nonce = template.getExpire(RedisLiberacaoStore.chaveNonce("h1"))!!
        val reserva = template.getExpire(RedisLiberacaoStore.chaveReserva("h1"))!!
        assertTrue(reserva > 300, "nao e mais o ttl fixo de 5 minutos: $reserva")
        assertTrue(kotlin.math.abs(nonce - reserva) <= 1, "nonce $nonce reserva $reserva")
    }

    @Test
    fun `consumir apaga o nonce mesmo com a reserva expirada`() {
        store.emitir("h1", lib(), Duration.ofMinutes(30), 1, Duration.ofMinutes(5))
        store.consumir("h1", lib(), "token-que-nao-reservou")
        assertNull(store.buscar("h1"))
    }

    @Test
    fun `emissao, cancelamento, falhas e solicitacao`() {
        store.registrarEmissao("FRETE_TROCA", 658, 7, EmissaoOtp("L1", "Liberador", "agora", null, null), Duration.ofMinutes(5))
        assertEquals("L1", store.emissao("FRETE_TROCA", 658, 7)!!.geradoPorId)
        assertNull(store.emissao("FRETE_TROCA", 658, 8))

        store.emitir("h1", lib(), Duration.ofMinutes(30), 1, Duration.ofMinutes(5))
        store.cancelar(658, "V1", "FRETE_TROCA")
        assertNull(store.buscar("h1"))

        assertEquals(1L, store.registrarFalha(658, "FRETE_TROCA", "V1", Duration.ofMinutes(10)))
        assertEquals(2L, store.registrarFalha(658, "FRETE_TROCA", "V1", Duration.ofMinutes(10)))
        assertEquals(1L, store.registrarFalha(658, "FRETE_TROCA", "V2", Duration.ofMinutes(10)), "por usuario")
        assertEquals(1L, store.registrarFalha(658, "FRETE_TROCA", null, Duration.ofMinutes(10)), "contador do contrato")
        assertEquals(2L, store.falhas(658, "FRETE_TROCA", "V1"))
        store.limparFalhas(658, "FRETE_TROCA", "V1")
        assertEquals(0L, store.falhas(658, "FRETE_TROCA", "V1"))
        assertEquals(1L, store.falhas(658, "FRETE_TROCA", "V2"))

        assertTrue(store.marcarSolicitacao(658, "V1", "FRETE_TROCA", Duration.ofMinutes(1)))
        assertFalse(store.marcarSolicitacao(658, "V1", "FRETE_TROCA", Duration.ofMinutes(1)))
    }

    @Test
    fun `sem Redis falha fechado`() {
        val semRedis = RedisLiberacaoStore(provider(null), JsonMapper.builder().build())
        assertThrows<LiberacaoIndisponivelException> { semRedis.buscar("h1") }
    }
}
