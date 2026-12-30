package br.andrew.sap.services.comercial.operacao

import br.andrew.sap.infrastructure.json.JacksonMappers
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.ResponseStatus
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap

enum class SituacaoOperacao { PENDENTE, EXECUTANDO, CONCLUIDO, ERRO;
    val ativa: Boolean get() = this == PENDENTE || this == EXECUTANDO
}

data class DocumentoGerado(val tipo: String, val docEntry: Int, val docNum: Int? = null)

/** Erro de operacao com codigo estavel para a tela (ex.: PREVIA_DIVERGENTE). */
interface ErroComCodigo {
    val codigo: String
    /** O que ja foi gravado antes da falha, para a tela listar. */
    val documentos: List<DocumentoGerado> get() = emptyList()
}

/** O que uma operacao gravou e o que o usuario precisa saber dela (ex.: saldo que ficou para baixa manual). */
data class ResultadoOperacao(val documentos: List<DocumentoGerado>, val avisos: List<String> = emptyList())

/**
 * State of an asynchronous contract operation (link/replace, advance return, delivery return).
 * The id is the natural key of the operation (e.g. contract + new DocEntry), so resubmitting the same
 * request finds the same state instead of starting a second write.
 */
data class OperacaoVendaFutura(
    val id: String,
    val tipo: String,
    val contrato: Int,
    val situacao: SituacaoOperacao,
    val usuario: String,
    val mensagem: String? = null,
    val documentos: List<DocumentoGerado> = emptyList(),
    val criadaEm: String = OffsetDateTime.now().toString(),
    val atualizadaEm: String = OffsetDateTime.now().toString(),
    /** Token of the run that owns this state; transitions compare it (see [OperacaoStore.substituir]). */
    val execucao: String = "",
    /** Warnings of a completed operation (pt-BR), e.g. a remainder left for manual settlement. */
    val avisos: List<String> = emptyList(),
    /** Stable error code of a failed operation ([ErroComCodigo]), e.g. PREVIA_DIVERGENTE; null otherwise. */
    val codigo: String? = null,
) {
    fun com(situacao: SituacaoOperacao, mensagem: String? = this.mensagem, documentos: List<DocumentoGerado> = this.documentos,
            avisos: List<String> = this.avisos) =
        copy(situacao = situacao, mensagem = mensagem, documentos = documentos, avisos = avisos, atualizadaEm = OffsetDateTime.now().toString())
}

@ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
class OperacaoIndisponivelException(cause: Throwable) :
    RuntimeException("Não foi possível registrar a operação do contrato; tente novamente", cause)

interface OperacaoStore {
    fun buscar(id: String): OperacaoVendaFutura?
    /** Creates only if absent; returns false when another request created it first. */
    fun criar(operacao: OperacaoVendaFutura): Boolean
    fun salvar(operacao: OperacaoVendaFutura)
    /**
     * Compare-and-set: writes [nova] only if the stored state still has the situation and run token of
     * [esperada]. A run (or retry) that lost the race must not overwrite the newer state.
     */
    fun substituir(esperada: OperacaoVendaFutura, nova: OperacaoVendaFutura): Boolean
}

/**
 * Redis when available (24 h TTL, shared by every instance); otherwise in memory, which only works
 * for a single instance, the same fallback as the contract lock. Redis errors never fall back
 * silently: they become [OperacaoIndisponivelException].
 */
@Component
class RedisOperacaoStore(private val redis: ObjectProvider<StringRedisTemplate>) : OperacaoStore {
    private val locais = ConcurrentHashMap<String, OperacaoVendaFutura>()
    private val mapper = JacksonMappers.kotlin()

    private fun <T> comRedis(local: () -> T, bloco: (StringRedisTemplate) -> T): T {
        val template = redis.ifAvailable ?: return local()
        return try {
            bloco(template)
        } catch (e: Exception) {
            throw OperacaoIndisponivelException(e)
        }
    }

    override fun buscar(id: String): OperacaoVendaFutura? = comRedis({ locais[id] }) { r ->
        r.opsForValue().get(chave(id))?.let { mapper.readValue(it, OperacaoVendaFutura::class.java) }
    }

    override fun criar(operacao: OperacaoVendaFutura): Boolean = comRedis({ locais.putIfAbsent(operacao.id, operacao) == null }) { r ->
        r.opsForValue().setIfAbsent(chave(operacao.id), mapper.writeValueAsString(operacao), TTL) == true
    }

    override fun salvar(operacao: OperacaoVendaFutura) = comRedis({ locais[operacao.id] = operacao }) { r ->
        r.opsForValue().set(chave(operacao.id), mapper.writeValueAsString(operacao), TTL)
    }

    override fun substituir(esperada: OperacaoVendaFutura, nova: OperacaoVendaFutura): Boolean {
        require(esperada.id == nova.id) { "Operações diferentes" }
        return comRedis({
            var trocou = false
            locais.computeIfPresent(esperada.id) { _, atual ->
                if (mesmaVersao(atual, esperada)) { trocou = true; nova } else atual
            }
            trocou
        }) { r ->
            r.execute(SUBSTITUIR, listOf(chave(nova.id)), esperada.situacao.name, esperada.execucao,
                mapper.writeValueAsString(nova), TTL.toSeconds().toString()) == 1L
        }
    }

    private fun mesmaVersao(atual: OperacaoVendaFutura, esperada: OperacaoVendaFutura) =
        atual.situacao == esperada.situacao && atual.execucao == esperada.execucao

    companion object {
        private val SUBSTITUIR = DefaultRedisScript(
            "local atual = redis.call('get', KEYS[1]) " +
                "if not atual then return 0 end " +
                "local v = cjson.decode(atual) " +
                "if v.situacao == ARGV[1] and (v.execucao or '') == ARGV[2] then " +
                "redis.call('set', KEYS[1], ARGV[3], 'EX', tonumber(ARGV[4])) return 1 end " +
                "return 0",
            Long::class.java)
        val TTL: Duration = Duration.ofHours(24)
        fun chave(id: String) = "sap-rovema:vf-operacao:$id"
    }
}
