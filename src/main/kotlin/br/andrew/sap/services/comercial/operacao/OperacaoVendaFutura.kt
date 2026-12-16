package br.andrew.sap.services.comercial.operacao

import br.andrew.sap.infrastructure.json.JacksonMappers
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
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
) {
    fun com(situacao: SituacaoOperacao, mensagem: String? = this.mensagem, documentos: List<DocumentoGerado> = this.documentos) =
        copy(situacao = situacao, mensagem = mensagem, documentos = documentos, atualizadaEm = OffsetDateTime.now().toString())
}

@ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
class OperacaoIndisponivelException(cause: Throwable) :
    RuntimeException("Nao foi possivel registrar a operacao do contrato; tente novamente", cause)

interface OperacaoStore {
    fun buscar(id: String): OperacaoVendaFutura?
    /** Creates only if absent; returns false when another request created it first. */
    fun criar(operacao: OperacaoVendaFutura): Boolean
    fun salvar(operacao: OperacaoVendaFutura)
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

    companion object {
        val TTL: Duration = Duration.ofHours(24)
        fun chave(id: String) = "sap-rovema:vf-operacao:$id"
    }
}
