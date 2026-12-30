package br.andrew.sap.controllers.handler

import br.andrew.sap.services.uzzipay.UzziPayHttpException
import br.andrew.sap.services.uzzipay.UzziPayPixTokenException

object UzziPayErrorCauseTranslator {
    fun tokenFailureMessage(t: Throwable): String? {
        val failure = generateSequence(t) { it.cause }.filterIsInstance<UzziPayPixTokenException>().firstOrNull() ?: return null
        val operacao = if (failure.verificandoPixAnterior) {
            "Não foi possível confirmar o pagamento do PIX anterior. A geração de PIX foi interrompida."
        } else {
            "A geração de PIX foi interrompida."
        }
        return when (failure.status?.value()) {
            401, 403 -> "A UzziPay recusou o acesso do portal. $operacao Avise a Tecnologia."
            else -> "A UzziPay está indisponível. $operacao Tente novamente em instantes."
        }
    }

    fun causeBy(t: Throwable): String? {
        generateSequence(t) { it.cause }.filterIsInstance<UzziPayHttpException>().firstOrNull()?.let {
            return it.providerCause?.displayMessage
        }
        return t.cause?.message
    }
}
