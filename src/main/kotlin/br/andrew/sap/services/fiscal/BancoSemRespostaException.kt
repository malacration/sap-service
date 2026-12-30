package br.andrew.sap.services.fiscal

import org.slf4j.LoggerFactory
import org.springframework.web.client.RestClientException

/** O BankPlus nao respondeu, recusou ou esta mal configurado: quem imprime recebe um texto que entende, e o detalhe fica no log. */
class BancoSemRespostaException(causa: Exception) :
    RuntimeException("Não foi possível gerar o boleto agora: o banco não respondeu. Tente novamente em alguns minutos.", causa)

private val logger = LoggerFactory.getLogger(BancoSemRespostaException::class.java)

fun <T> lendoBoletoNoBanco(consultar: () -> T): T = try {
    consultar()
} catch (e: RestClientException) {
    throw falha(e)
} catch (e: IllegalArgumentException) { // endereco invalido ("URI is not absolute")
    throw falha(e)
}

private fun falha(e: Exception): BancoSemRespostaException {
    logger.error("BankPlus falhou ao imprimir o boleto", e)
    return BancoSemRespostaException(e)
}
