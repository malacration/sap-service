package br.andrew.sap.services.security.liberacao

import java.time.Duration

/**
 * Quem gerou o OTP de uma regra para um contrato, numa janela. Gravado no GET /trava/otp e lido na
 * troca do codigo: e o que permite auditar quem liberou (o OTP sozinho nao diz) e levar adiante os
 * parametros que o liberador informou (teto de desconto, novo vencimento).
 */
data class EmissaoOtp(
    val geradoPorId: String,
    val geradoPorNome: String,
    val emitidoEm: String,
    /** Teto (%) informado pelo liberador. Obrigatorio na DESCONTO_CONTRATO (nunca ilimitado). */
    val limite: Double? = null,
    /** Novo vencimento (yyyy-MM-dd) informado pelo liberador. Usado so pela INADIMPLENCIA_CONTRATO. */
    val vencimento: String? = null,
    /** Frete por unidade aprovado pelo liberador. Obrigatorio na FRETE_TROCA: a troca exige o mesmo valor. */
    val frete: java.math.BigDecimal? = null,
    /** Origem + id de quem gerou (Solicitante.chave): impede o proprio liberador de usar o codigo. */
    val geradoPorChave: String? = null,
    /** Login only for checking the display name; never copied to history. */
    val geradoPorLogin: String? = null,
    /** Colaborador (OHEM.empID) e vendedor (OSLP.SlpCode) de quem gerou: a mesma pessoa pode voltar com outra chave. */
    val geradoPorEmpId: Int? = null,
    val geradoPorSlpCode: Int? = null,
)

/** O que um nonce libera. Imutavel depois de emitido. */
data class Liberacao(
    val contrato: Int,
    val usuario: String,
    val regra: String,
    val operacao: String,
    val emitidoEm: String,
    val expiraEm: String,
    val geradoPorId: String,
    val geradoPorNome: String,
    val limite: Double? = null,
    val vencimento: String? = null,
    val frete: java.math.BigDecimal? = null,
    /** Verified display names are retained with the nonce so the audit event does not depend on request context. */
    val usuarioNome: String? = null,
    val usuarioLogin: String? = null,
    val geradoPorChave: String? = null,
    val geradoPorLogin: String? = null,
) {
    fun regraEnum(): RegraLiberacaoContrato = RegraLiberacaoContrato.exigir(regra)
}

sealed interface ResultadoReserva {
    data object Ok : ResultadoReserva
    data class Inexistente(val hash: String) : ResultadoReserva
    data class JaReservado(val hash: String) : ResultadoReserva
}

/**
 * Armazenamento das liberacoes. A implementacao de producao e o Redis (RedisLiberacaoStore); toda
 * falha de acesso vira LiberacaoIndisponivelException e a operacao e recusada (falha fechada).
 *
 * Nunca recebe o nonce nem o codigo em claro: so o SHA-256 do nonce.
 */
interface LiberacaoStore {
    fun registrarEmissao(regra: String, contrato: Int, janela: Long, emissao: EmissaoOtp, ttl: Duration)
    fun emissao(regra: String, contrato: Int, janela: Long): EmissaoOtp?

    /**
     * Grava o nonce e o indice "um ativo por contrato + usuario + regra" (o anterior e apagado), e
     * marca o codigo da janela como usado. Atomico.
     * @return false se o codigo daquela janela ja gerou um nonce (nada e gravado).
     */
    fun emitir(hash: String, liberacao: Liberacao, ttl: Duration, janela: Long, codigoUsadoTtl: Duration): Boolean

    fun buscar(hash: String): Liberacao?

    /**
     * Reserva todos ou nenhum. A reserva impede que dois envios simultaneos usem o mesmo nonce e dura
     * o que resta do nonce (`ttl` so quando o nonce nao tem expiracao): reserva presa por falha depois
     * da gravacao expira junto com o nonce, que nao volta a valer.
     */
    fun reservar(hashes: List<String>, token: String, ttl: Duration): ResultadoReserva

    /** Apaga o nonce (uso unico), a reserva e o indice. Chamado so depois da gravacao no SAP dar certo. */
    fun consumir(hash: String, liberacao: Liberacao, token: String)

    /** Desfaz a reserva sem consumir (a gravacao no SAP falhou). */
    fun liberar(hash: String, token: String)

    /** Apaga o nonce ativo de contrato + usuario + regra, se existir. */
    fun cancelar(contrato: Int, usuario: String, regra: String)

    /**
     * Conta uma tentativa de codigo (atomico, ANTES de validar) e devolve o total da janela de bloqueio.
     * `usuario` nulo = contador do contrato inteiro (teto mais alto, contra varios usuarios).
     */
    fun registrarFalha(contrato: Int, regra: String, usuario: String?, ttl: Duration): Long
    fun falhas(contrato: Int, regra: String, usuario: String?): Long
    /** Codigo aceito: zera o contador do usuario. */
    fun limparFalhas(contrato: Int, regra: String, usuario: String)

    /** Marca uma solicitacao para nao repetir o aviso em sequencia. false = ja havia uma recente. */
    fun marcarSolicitacao(contrato: Int, usuario: String, regra: String, ttl: Duration): Boolean
}

class LiberacaoIndisponivelException(causa: Throwable? = null) : RuntimeException(
    "Liberação por código indisponível no momento (armazenamento fora do ar). Tente novamente em instantes.", causa)
