package br.andrew.sap.services.security.liberacao

import java.time.Duration

/**
 * Mesma semantica do RedisLiberacaoStore, sem expiracao por tempo (os testes controlam o relogio do
 * servico). O comportamento dos scripts Lua contra um Redis de verdade fica em RedisLiberacaoStoreIT.
 */
class InMemoryLiberacaoStore : LiberacaoStore {
    val emissoes = mutableMapOf<String, EmissaoOtp>()
    val nonces = mutableMapOf<String, Liberacao>()
    val reservas = mutableMapOf<String, String>()
    val ativas = mutableMapOf<String, String>()
    val codigosUsados = mutableSetOf<String>()
    val falhasPor = mutableMapOf<String, Long>()
    val solicitacoes = mutableSetOf<String>()
    var indisponivel = false

    private fun check() { if (indisponivel) throw LiberacaoIndisponivelException() }

    override fun registrarEmissao(regra: String, contrato: Int, janela: Long, emissao: EmissaoOtp, ttl: Duration) {
        check(); emissoes["$regra:$contrato:$janela"] = emissao
    }

    override fun emissao(regra: String, contrato: Int, janela: Long): EmissaoOtp? {
        check(); return emissoes["$regra:$contrato:$janela"]
    }

    override fun emitir(hash: String, liberacao: Liberacao, ttl: Duration, janela: Long, codigoUsadoTtl: Duration): Boolean {
        check()
        if (!codigosUsados.add("${liberacao.regra}:${liberacao.contrato}:$janela")) return false
        val ativa = "${liberacao.contrato}:${liberacao.regra}:${liberacao.usuario}"
        ativas[ativa]?.let { nonces.remove(it) }
        nonces[hash] = liberacao
        ativas[ativa] = hash
        return true
    }

    override fun buscar(hash: String): Liberacao? { check(); return nonces[hash] }

    override fun reservar(hashes: List<String>, token: String, ttl: Duration): ResultadoReserva {
        check()
        hashes.forEach {
            if (!nonces.containsKey(it)) return ResultadoReserva.Inexistente(it)
            if (reservas.containsKey(it)) return ResultadoReserva.JaReservado(it)
        }
        hashes.forEach { reservas[it] = token }
        return ResultadoReserva.Ok
    }

    override fun consumir(hash: String, liberacao: Liberacao, token: String) {
        check()
        nonces.remove(hash)
        if (reservas[hash] == token) reservas.remove(hash)
        val ativa = "${liberacao.contrato}:${liberacao.regra}:${liberacao.usuario}"
        if (ativas[ativa] == hash) ativas.remove(ativa)
    }

    override fun liberar(hash: String, token: String) {
        check(); if (reservas[hash] == token) reservas.remove(hash)
    }

    override fun cancelar(contrato: Int, usuario: String, regra: String) {
        check()
        ativas.remove("$contrato:$regra:$usuario")?.let { nonces.remove(it) }
    }

    override fun registrarFalha(contrato: Int, regra: String, usuario: String?, ttl: Duration): Long {
        check(); return falhasPor.merge("$contrato:$regra:${usuario ?: "*"}", 1L, Long::plus)!!
    }

    override fun falhas(contrato: Int, regra: String, usuario: String?): Long {
        check(); return falhasPor["$contrato:$regra:${usuario ?: "*"}"] ?: 0L
    }

    override fun limparFalhas(contrato: Int, regra: String, usuario: String) {
        check(); falhasPor.remove("$contrato:$regra:$usuario")
    }

    override fun marcarSolicitacao(contrato: Int, usuario: String, regra: String, ttl: Duration): Boolean {
        check(); return solicitacoes.add("$contrato:$regra:$usuario")
    }
}
