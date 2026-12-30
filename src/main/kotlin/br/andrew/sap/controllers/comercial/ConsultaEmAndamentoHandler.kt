package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler

/** A leitura continua no servidor: a tela repete o mesmo pedido daqui a pouco e recebe o resultado dela. */
@ControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class ConsultaEmAndamentoHandler {
    @ExceptionHandler(ConsultaEmAndamentoException::class)
    fun emAndamento(e: ConsultaEmAndamentoException) = resposta(e)

    companion object {
        /** Para o controller que ja trata IllegalStateException: o tratamento dele vence este, e o codigo se perdia. */
        fun resposta(e: ConsultaEmAndamentoException): ResponseEntity<Map<String, String?>> =
            ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("message" to e.message, "mensagem" to e.message, "codigo" to e.codigo))
    }
}
