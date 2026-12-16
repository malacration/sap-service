package br.andrew.sap.services.comercial

import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Redis is required for coordination across instances; the local fallback only protects one JVM. */
@Service
class TravaContratoVendaFutura(private val redis: ObjectProvider<StringRedisTemplate>) {
    private val locais = ConcurrentHashMap.newKeySet<Int>()

    fun <T> executar(contrato: Int, acao: (verificar: () -> Unit) -> T): T {
        val template = redis.ifAvailable
        if (template == null) {
            check(locais.add(contrato)) { "Operacao em andamento para este contrato" }
            try {
                return acao { }
            } finally {
                locais.remove(contrato)
            }
        }
        val key = "vf:contrato:$contrato"
        val token = UUID.randomUUID().toString()
        check(template.opsForValue().setIfAbsent(key, token, TTL) == true) {
            "Operacao em andamento para este contrato"
        }
        val perdido = AtomicBoolean(false)
        val renovador = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "vf-lock-renewal").apply { isDaemon = true }
        }
        try {
            renovador.scheduleAtFixedRate({
                try {
                    if (template.execute(RENOVAR, listOf(key), token, TTL.toSeconds().toString()) != 1L)
                        perdido.set(true)
                } catch (_: Exception) {
                    perdido.set(true)
                }
            }, 20, 20, TimeUnit.SECONDS)
            return acao {
                check(!perdido.get() && template.opsForValue().get(key) == token) {
                    "A trava do contrato foi perdida; atualize a operacao antes de tentar novamente"
                }
            }
        } finally {
            renovador.shutdownNow()
            template.execute(LIBERAR, listOf(key), token)
        }
    }

    companion object {
        private val TTL = Duration.ofSeconds(60)
        private val RENOVAR = DefaultRedisScript(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('expire', KEYS[1], ARGV[2]) else return 0 end",
            Long::class.java)
        private val LIBERAR = DefaultRedisScript(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long::class.java)
    }
}
