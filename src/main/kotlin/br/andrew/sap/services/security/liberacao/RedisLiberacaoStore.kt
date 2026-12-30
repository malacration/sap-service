package br.andrew.sap.services.security.liberacao

import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Duration

/**
 * Liberacoes por contrato no Redis. Toda operacao que decide algo (emitir, reservar, consumir) roda
 * num script Lua: nenhum outro comando entra no meio, entao dois envios simultaneos nao conseguem
 * usar o mesmo nonce, nem o mesmo codigo gera dois nonces.
 *
 * Sem Redis nao ha liberacao: qualquer falha de acesso vira LiberacaoIndisponivelException.
 */
@Component
class RedisLiberacaoStore(
    private val redisProvider: ObjectProvider<StringRedisTemplate>,
    private val mapper: ObjectMapper,
) : LiberacaoStore {

    private fun <T> redis(bloco: (StringRedisTemplate) -> T): T {
        val template = redisProvider.ifAvailable ?: throw LiberacaoIndisponivelException()
        return try {
            bloco(template)
        } catch (e: LiberacaoIndisponivelException) {
            throw e
        } catch (e: Exception) {
            throw LiberacaoIndisponivelException(e)
        }
    }

    override fun registrarEmissao(regra: String, contrato: Int, janela: Long, emissao: EmissaoOtp, ttl: Duration) {
        redis { it.opsForValue().set(chaveEmissao(regra, contrato, janela), mapper.writeValueAsString(emissao), ttl) }
    }

    override fun emissao(regra: String, contrato: Int, janela: Long): EmissaoOtp? = redis { r ->
        r.opsForValue().get(chaveEmissao(regra, contrato, janela))?.let { mapper.readValue(it, EmissaoOtp::class.java) }
    }

    override fun emitir(hash: String, liberacao: Liberacao, ttl: Duration, janela: Long, codigoUsadoTtl: Duration): Boolean =
        redis { r ->
            val ativa = chaveAtiva(liberacao.contrato, liberacao.usuario, liberacao.regra)
            val anterior = r.opsForValue().get(ativa) ?: ""
            val resultado = r.execute(
                SCRIPT_EMITIR,
                listOf(
                    chaveCodigoUsado(liberacao.regra, liberacao.contrato, janela),
                    ativa,
                    chaveNonce(hash),
                    chaveNonce(anterior.ifEmpty { "-" }),
                ),
                mapper.writeValueAsString(liberacao),
                ttl.toMillis().toString(),
                codigoUsadoTtl.toMillis().toString(),
                hash,
                anterior,
            )
            resultado == 1L
        }

    override fun buscar(hash: String): Liberacao? = redis { r ->
        r.opsForValue().get(chaveNonce(hash))?.let { mapper.readValue(it, Liberacao::class.java) }
    }

    override fun reservar(hashes: List<String>, token: String, ttl: Duration): ResultadoReserva {
        if (hashes.isEmpty()) return ResultadoReserva.Ok
        val chaves = hashes.flatMap { listOf(chaveNonce(it), chaveReserva(it)) }
        val resultado = redis { it.execute(SCRIPT_RESERVAR, chaves, ttl.toMillis().toString(), token) } ?: 0L
        if (resultado == 1L) return ResultadoReserva.Ok
        // -i: i e a posicao (1-based) da chave que falhou; impar = nonce, par = reserva
        val posicao = (-resultado).toInt()
        val hash = hashes[(posicao - 1) / 2]
        return if (posicao % 2 == 1) ResultadoReserva.Inexistente(hash) else ResultadoReserva.JaReservado(hash)
    }

    override fun consumir(hash: String, liberacao: Liberacao, token: String) {
        redis {
            it.execute(SCRIPT_CONSUMIR,
                listOf(chaveNonce(hash), chaveReserva(hash), chaveAtiva(liberacao.contrato, liberacao.usuario, liberacao.regra)),
                token, hash)
        }
    }

    override fun liberar(hash: String, token: String) {
        redis { it.execute(SCRIPT_COMPARA_E_APAGA, listOf(chaveReserva(hash)), token) }
    }

    override fun cancelar(contrato: Int, usuario: String, regra: String) {
        redis { r ->
            val ativa = chaveAtiva(contrato, usuario, regra)
            val hash = r.opsForValue().get(ativa) ?: return@redis
            r.execute(SCRIPT_CANCELAR, listOf(ativa, chaveNonce(hash)), hash)
        }
    }

    override fun registrarFalha(contrato: Int, regra: String, usuario: String?, ttl: Duration): Long = redis {
        it.execute(SCRIPT_INCR_COM_TTL, listOf(chaveFalhas(contrato, regra, usuario)), ttl.toMillis().toString()) ?: 0L
    }

    override fun falhas(contrato: Int, regra: String, usuario: String?): Long = redis {
        it.opsForValue().get(chaveFalhas(contrato, regra, usuario))?.toLongOrNull() ?: 0L
    }

    override fun limparFalhas(contrato: Int, regra: String, usuario: String) {
        redis { it.delete(chaveFalhas(contrato, regra, usuario)) }
    }

    override fun marcarSolicitacao(contrato: Int, usuario: String, regra: String, ttl: Duration): Boolean = redis {
        it.opsForValue().setIfAbsent(chaveSolicitacao(contrato, usuario, regra), "1", ttl) == true
    }

    companion object {
        const val PREFIXO = "sap-rovema:vf-liberacao:"

        fun chaveEmissao(regra: String, contrato: Int, janela: Long) = "${PREFIXO}emissao:$regra:$contrato:$janela"
        fun chaveCodigoUsado(regra: String, contrato: Int, janela: Long) = "${PREFIXO}codigo-usado:$regra:$contrato:$janela"
        fun chaveNonce(hash: String) = "${PREFIXO}nonce:$hash"
        fun chaveReserva(hash: String) = "${PREFIXO}reserva:$hash"
        fun chaveAtiva(contrato: Int, usuario: String, regra: String) = "${PREFIXO}ativa:$contrato:$regra:$usuario"
        fun chaveFalhas(contrato: Int, regra: String, usuario: String? = null) =
            if (usuario == null) "${PREFIXO}falhas:$contrato:$regra" else "${PREFIXO}falhas:$contrato:$regra:u:$usuario"
        fun chaveSolicitacao(contrato: Int, usuario: String, regra: String) = "${PREFIXO}solicitacao:$contrato:$regra:$usuario"

        /**
         * KEYS: 1 codigo usado, 2 indice ativo, 3 nonce novo, 4 nonce anterior.
         * ARGV: 1 payload, 2 ttl do nonce (ms), 3 ttl do codigo usado (ms), 4 hash novo, 5 hash anterior lido antes.
         * O nonce anterior so e apagado se o indice ainda aponta para ele.
         */
        val SCRIPT_EMITIR = DefaultRedisScript(
            """
            if not redis.call('SET', KEYS[1], '1', 'NX', 'PX', ARGV[3]) then
                return 0
            end
            local anterior = redis.call('GET', KEYS[2])
            if anterior and anterior == ARGV[5] then
                redis.call('DEL', KEYS[4])
            end
            redis.call('SET', KEYS[3], ARGV[1], 'PX', ARGV[2])
            redis.call('SET', KEYS[2], ARGV[4], 'PX', ARGV[2])
            return 1
            """.trimIndent(),
            Long::class.java
        )

        /**
         * KEYS em pares (nonce, reserva). ARGV: 1 ttl da reserva (ms) para nonce sem expiracao, 2 token.
         * Tudo ou nada. A reserva vale o PTTL restante do nonce.
         */
        val SCRIPT_RESERVAR = DefaultRedisScript(
            """
            for i = 1, #KEYS, 2 do
                if redis.call('EXISTS', KEYS[i]) == 0 then
                    return -i
                end
                if redis.call('EXISTS', KEYS[i + 1]) == 1 then
                    return -(i + 1)
                end
            end
            for i = 1, #KEYS, 2 do
                local ttl = redis.call('PTTL', KEYS[i])
                if ttl <= 0 then
                    ttl = tonumber(ARGV[1])
                end
                redis.call('SET', KEYS[i + 1], ARGV[2], 'PX', ttl)
            end
            return 1
            """.trimIndent(),
            Long::class.java
        )

        /**
         * KEYS: 1 nonce, 2 reserva, 3 indice ativo. ARGV: 1 token, 2 hash.
         * O nonce e apagado sempre: a gravacao ja aconteceu, entao ele nao pode valer de novo nem se a
         * reserva tiver expirado no meio do caminho.
         */
        val SCRIPT_CONSUMIR = DefaultRedisScript(
            """
            redis.call('DEL', KEYS[1])
            if redis.call('GET', KEYS[2]) == ARGV[1] then
                redis.call('DEL', KEYS[2])
            end
            if redis.call('GET', KEYS[3]) == ARGV[2] then
                redis.call('DEL', KEYS[3])
            end
            return 1
            """.trimIndent(),
            Long::class.java
        )

        val SCRIPT_COMPARA_E_APAGA = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """.trimIndent(),
            Long::class.java
        )

        /** KEYS: 1 indice ativo, 2 nonce. ARGV: 1 hash lido do indice. */
        val SCRIPT_CANCELAR = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                redis.call('DEL', KEYS[2])
                redis.call('DEL', KEYS[1])
                return 1
            end
            return 0
            """.trimIndent(),
            Long::class.java
        )

        val SCRIPT_INCR_COM_TTL = DefaultRedisScript(
            """
            local total = redis.call('INCR', KEYS[1])
            if total == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return total
            """.trimIndent(),
            Long::class.java
        )
    }
}
