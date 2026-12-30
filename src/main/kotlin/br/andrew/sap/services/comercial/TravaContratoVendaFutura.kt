package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.sha256Hex

import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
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
class TravaContratoVendaFutura(
    private val redis: ObjectProvider<StringRedisTemplate>,
    @Value("\${venda-futura.trava-local-permitida:false}") private val travaLocalPermitida: Boolean = false,
) {
    private val locais = ConcurrentHashMap.newKeySet<String>()
    /** Contrato -> nanoTime da ultima gravacao nesta instancia. */
    private val alterados = ConcurrentHashMap<Int, Long>()
    /** Sem Redis: ordem -> envio anotado e o nanoTime em que ele deixa de valer. */
    private val envios = ConcurrentHashMap<Int, Pair<String, Long>>()
    private val logger = LoggerFactory.getLogger(TravaContratoVendaFutura::class.java)

    /** Snapshot for a fast 409 before queueing work; the worker still takes the lock itself. */
    fun ocupado(contrato: Int): Boolean {
        val chave = chaveContrato(contrato)
        val template = redis.ifAvailable ?: run {
            exigirTravaLocal()
            return chave in locais
        }
        return template.hasKey(chave) == true
    }

    fun <T> executar(contrato: Int, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(listOf(chaveContrato(contrato)), "Operação em andamento para este contrato", acao)

    /** A decisao de uma venda retida: por fora da trava do contrato. */
    fun <T> executarAutorizacao(id: Int, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(listOf("autorizacao:$id"), "Esta autorização está sendo decidida; tente novamente em instantes", acao)

    fun <T> executarCarregamento(id: Int, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(listOf("carregamento:$id"), "A ordem $id está sendo alterada ou faturada; aguarde terminar.", acao)

    /** O frete ainda nao cobrado e do pedido, nao da ordem: duas ordens com o mesmo pedido nao faturam ao mesmo tempo. */
    fun <T> executarFaturamentoPedidos(docEntries: Collection<Int>, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(docEntries.toSortedSet().map { "faturamento:pedido:$it" },
            "Um pedido desta ordem está sendo faturado em outra ordem; aguarde terminar e tente novamente.", acao)

    /** Duas ordens salvas ao mesmo tempo com o mesmo pedido: cada uma o veria livre, e ele sairia da primeira sem aviso. */
    fun <T> executarVinculoPedidos(docEntries: Collection<Int>, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(docEntries.toSortedSet().map { "carregamento:pedido:$it" },
            "Um pedido desta ordem está sendo gravado em outra operação; aguarde terminar e tente novamente.", acao)

    fun <T> executarPixPedido(docEntry: Int, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(listOf("pix:pedido:$docEntry"), "Operação PIX em andamento para este pedido", acao)

    fun <T> executarPixNota(docEntry: Int, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(listOf("pix:nota:$docEntry"), "Operação PIX em andamento para esta nota", acao)

    fun <T> executarPixAdiantamento(docEntry: Int, pedido: Int?, contrato: Int?, acao: (verificar: () -> Unit) -> T): T =
        when {
            contrato != null -> executar(contrato, acao)
            pedido != null -> executarPixPedido(pedido, acao)
            else -> executarAdiantamentos(listOf(docEntry), acao)
        }

    fun <T> executarBaixaPix(referencia: String, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(listOf("pix:baixa:${sha256Hex(referencia)}"), "Baixa PIX em andamento", acao)

    /**
     * Envio de notas da ordem de carregamento cujo resultado ainda nao se sabe; nulo = nenhum. Fica fora da trava, que acaba junto com a
     * operacao (ou com a instancia que caiu), enquanto o SAP ainda pode estar gravando. Usar com a trava da ordem.
     */
    fun envioPendente(ordem: Int): String? {
        val template = redis.ifAvailable ?: return envios[ordem]?.takeIf { it.second - System.nanoTime() > 0 }?.first
        return template.opsForValue().get(chaveEnvio(ordem))
    }

    fun anotarEnvio(ordem: Int, envio: String, prazo: Duration) {
        val template = redis.ifAvailable
        if (template == null) envios[ordem] = envio to System.nanoTime() + prazo.toNanos()
        else template.opsForValue().set(chaveEnvio(ordem), envio, prazo)
    }

    /** Resultado conhecido. So apaga o proprio [envio]: com a trava perdida, o anotado pode ser de outra operacao. */
    fun esquecerEnvio(ordem: Int, envio: String) {
        try {
            val template = redis.ifAvailable
            if (template == null) envios.computeIfPresent(ordem) { _, atual -> atual.takeIf { it.first != envio } }
            else template.execute(LIBERAR, listOf(chaveEnvio(ordem)), envio)
        } catch (e: Exception) {
            logger.warn("Carregamento {}: o envio concluido continua anotado ate expirar", ordem, e)
        }
    }

    /** Locks every advance (sorted, deduplicated); call inside [executar] and verify both leases before writing. */
    fun <T> executarAdiantamentos(docEntries: Collection<Int>, acao: (verificar: () -> Unit) -> T): T =
        executarChaves(docEntries.toSortedSet().map { "vf:adiantamento:$it" },
            "Adiantamento em uso por outra operação; tente novamente em instantes", acao)

    private fun <T> executarChaves(chaves: List<String>, ocupado: String, acao: (verificar: () -> Unit) -> T): T {
        if (chaves.isEmpty()) return acao { }
        val template = redis.ifAvailable
        if (template == null) {
            exigirTravaLocal()
            val tomadas = mutableListOf<String>()
            try {
                chaves.forEach { if (locais.add(it)) tomadas += it else throw ContratoOcupadoException(ocupado) }
                return acao { }
            } finally {
                marcarAlterados(tomadas)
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
                    throw ContratoOcupadoException("A trava da operação foi perdida; atualize a operação antes de tentar novamente")
            }
        } finally {
            renovador.shutdownNow()
            // antes de liberar: quem pegar a trava livre ja encontra a marca
            marcarAlterados(tomadas)
            tomadas.forEach { chave ->
                try {
                    template.execute(LIBERAR, listOf(chave), token)
                } catch (e: Exception) {
                    logger.warn("Nao foi possivel liberar a trava {}; ela expirara automaticamente", chave, e)
                }
            }
        }
    }

    private fun marcarAlterados(chaves: List<String>) = chaves.mapNotNull { it.removePrefix(PREFIXO_CONTRATO).toIntOrNull() }.forEach(::marcarAlterado)

    /** Anota que o contrato pode ter sido gravado agora (tambem quando a operacao falhou). A falha em anotar nao derruba a operacao. */
    fun marcarAlterado(contrato: Int) {
        listOf(contrato, QUALQUER_CONTRATO).forEach { alterados[it] = System.nanoTime() }
        try {
            val valores = redis.ifAvailable?.opsForValue() ?: return
            listOf(contrato, QUALQUER_CONTRATO).forEach { valores.set(chaveAlterado(it), "1", JANELA_ALTERADO) }
        } catch (e: Exception) {
            logger.warn("Contrato {}: gravacao nao anotada para as consultas em andamento", contrato, e)
        }
    }

    /** O contrato pode ter sido gravado, nesta ou em outra instancia, nos ultimos [tempo]. Na duvida, sim. */
    fun alteradoNosUltimos(contrato: Int, tempo: Duration): Boolean {
        if (alterados[contrato]?.let { System.nanoTime() - it <= tempo.toNanos() } == true) return true
        val perguntou = System.nanoTime()
        return try {
            // a idade vem do prazo que falta no Redis: o relogio das instancias pode divergir. Ele pode ter respondido so no fim da
            // espera, e ai a idade ja inclui essa demora: ela entra em [tempo], senao a gravacao pareceria anterior
            val falta = redis.ifAvailable?.getExpire(chaveAlterado(contrato), TimeUnit.MILLISECONDS) ?: return false
            val demora = Duration.ofNanos(System.nanoTime() - perguntou)
            falta >= 0 && JANELA_ALTERADO.toMillis() - falta <= (tempo + demora).toMillis() + FOLGA_MS
        } catch (e: Exception) {
            logger.warn("Contrato {}: nao foi possivel saber se mudou; a consulta sera refeita", contrato, e)
            true
        }
    }

    private fun exigirTravaLocal() {
        check(travaLocalPermitida) { "Redis indisponível: operação de venda futura bloqueada por falta de trava compartilhada" }
    }

    companion object {
        private val TTL = Duration.ofSeconds(60)
        /** Maior que o tempo em que uma leitura atrasada ainda pode ser entregue. */
        private val JANELA_ALTERADO = Duration.ofMinutes(5)
        private const val FOLGA_MS = 500L
        private const val PREFIXO_CONTRATO = "vf:contrato:"
        /** Para o que mostra varios contratos, como a lista. */
        const val QUALQUER_CONTRATO = 0
        private fun chaveAlterado(contrato: Int) = "vf:contrato-alterado:$contrato"
        private fun chaveEnvio(ordem: Int) = "carregamento:envio:$ordem"
        fun chaveContrato(contrato: Int) = "$PREFIXO_CONTRATO$contrato"
        private val RENOVAR = DefaultRedisScript(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('expire', KEYS[1], ARGV[2]) else return 0 end",
            Long::class.java)
        private val LIBERAR = DefaultRedisScript(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long::class.java)
    }
}
