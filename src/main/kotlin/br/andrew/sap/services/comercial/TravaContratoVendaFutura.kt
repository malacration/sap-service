package br.andrew.sap.services.comercial

import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Service
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.ResponseStatus
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@ResponseStatus(HttpStatus.CONFLICT)
class ContratoOcupadoException(message: String) : IllegalStateException(message)

/**
 * Leases for future-sale operations: one per contract (`vf:contrato:{id}`) and, for operations that
 * move an advance between contracts, one per advance (`vf:adiantamento:{docEntry}`), because two
 * contracts of the same customer can see the same free advance.
 *
 * Redis is required for coordination across instances; the local fallback only protects one JVM.
 * Acquisition never waits: a busy key fails at once (ContratoOcupadoException -> 409), so taking
 * several keys cannot deadlock.
 */
@Service
class TravaContratoVendaFutura(private val redis: ObjectProvider<StringRedisTemplate>) {
    private val locais = ConcurrentHashMap.newKeySet<String>()
    private val logger = LoggerFactory.getLogger(TravaContratoVendaFutura::class.java)

    /** Snapshot for a fast 409 before queueing work; the worker still takes the lock itself. */
    fun ocupado(contrato: Int): Boolean {
        val chave = chaveContrato(contrato)
        val template = redis.ifAvailable ?: return chave in locais
        return template.hasKey(chave) == true
    }

    fun <T> executar(contrato: Int, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(listOf(chaveContrato(contrato)), "Operacao em andamento para este contrato", acao)

    /** Locks every advance (sorted, deduplicated); call inside [executar] and verify both leases before writing. */
    fun <T> executarAdiantamentos(docEntries: Collection<Int>, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(docEntries.toSortedSet().map { "vf:adiantamento:$it" },
            "Adiantamento em uso por outra operacao; tente de novo em instantes", acao)

    private fun <T> executarChaves(chaves: List<String>, ocupado: String, acao: (verificar: () -> Unit) -> T): T {
        if (chaves.isEmpty()) return acao { }
        val template = redis.ifAvailable
        if (template == null) {
            val tomadas = mutableListOf<String>()
            try {
                chaves.forEach { if (locais.add(it)) tomadas += it else throw ContratoOcupadoException(ocupado) }
                return acao { }
            } finally {
                tomadas.forEach { locais.remove(it) }
            }
        }
        val token = UUID.randomUUID().toString()
        val tomadas = mutableListOf<String>()
        val perdido = AtomicBoolean(false)
        val renovador = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "vf-lock-renewal").apply { isDaemon = true }
        }
        try {
            chaves.forEach {
                if (template.opsForValue().setIfAbsent(it, token, TTL) != true) throw ContratoOcupadoException(ocupado)
                tomadas += it
            }
            renovador.scheduleAtFixedRate({
                tomadas.forEach { chave ->
                    try {
                        if (template.execute(RENOVAR, listOf(chave), token, TTL.toSeconds().toString()) != 1L)
                            perdido.set(true)
                    } catch (_: Exception) {
                        perdido.set(true)
                    }
                }
            }, 20, 20, TimeUnit.SECONDS)
            return acao {
                if (perdido.get() || tomadas.any { template.opsForValue().get(it) != token })
                    throw ContratoOcupadoException("A trava do contrato foi perdida; atualize a operacao antes de tentar novamente")
            }
        } finally {
            renovador.shutdownNow()
            tomadas.forEach { chave ->
                try {
                    template.execute(LIBERAR, listOf(chave), token)
                } catch (e: Exception) {
                    logger.warn("Nao foi possivel liberar a trava {}; ela expirara automaticamente", chave, e)
                }
            }
        }
    }

    companion object {
        private val TTL = Duration.ofSeconds(60)
        fun chaveContrato(contrato: Int) = "vf:contrato:$contrato"
        private val RENOVAR = DefaultRedisScript(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('expire', KEYS[1], ARGV[2]) else return 0 end",
            Long::class.java)
        private val LIBERAR = DefaultRedisScript(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long::class.java)
    }
}
