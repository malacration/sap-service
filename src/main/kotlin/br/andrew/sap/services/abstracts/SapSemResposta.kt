package br.andrew.sap.services.abstracts

import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.core5.http.ConnectionRequestTimeoutException
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

private val SEM_RESPOSTA = setOf(HttpStatus.BAD_GATEWAY, HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT).map { it.value() }

private fun causas(e: Throwable) = generateSequence(e) { it.cause }.take(10)

/**
 * O SAP nao respondeu: tempo esgotado, conexao recusada ou perdida, inclusive quando quem avisa e o proxy na frente dele. Numa
 * leitura isso nao diz nada sobre o dado, entao nao vale como "nao tem": quem le tenta de novo depois.
 */
fun sapSemResposta(e: Throwable): Boolean = causas(e).any {
    it is ResourceAccessException || it is SocketTimeoutException || it is SocketException ||
        (it is HttpServerErrorException && it.statusCode.value() in SEM_RESPOSTA)
}

/**
 * A chamada nem saiu daqui: sem conexao livre, sem conexao com o SAP ou sem sessao. So fala da chamada que falhou: use logo em volta da
 * gravacao, porque uma leitura que falhe assim depois dela tambem devolve verdadeiro.
 */
fun nadaEnviado(e: Throwable): Boolean = causas(e).any {
    it is SapIndisponivelException || it is SessaoIndisponivelException || it is ConnectException || it is ConnectTimeoutException ||
        it is NoRouteToHostException || it is UnknownHostException || it is ConnectionRequestTimeoutException
}

/** O login no Service Layer falhou sem recusa do SAP. A chamada que precisava dele nao foi enviada. */
class SessaoIndisponivelException(causa: RestClientException) :
    ResourceAccessException("Não foi possível entrar no Service Layer: ${causa.message}", causa.cause as? IOException ?: IOException(causa.message, causa))

/** O SAP nao respondeu antes de a gravacao sair: e seguro repetir. */
class SapIndisponivelException(cause: Throwable) :
    OperacaoNaoGravadaException("Não foi possível falar com o SAP e nada foi gravado. Tente novamente em instantes.", cause)
