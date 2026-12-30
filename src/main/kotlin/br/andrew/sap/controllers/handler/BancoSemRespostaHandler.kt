package br.andrew.sap.controllers.handler

import br.andrew.sap.services.fiscal.BancoSemRespostaException
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler

/** 503 com o motivo, sem o texto tecnico e sem alerta no Telegram. */
@ControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class BancoSemRespostaHandler {
    @ExceptionHandler(BancoSemRespostaException::class)
    fun semResposta(e: BancoSemRespostaException): ResponseEntity<ErroDto> =
        // a rota do PDF declara application/pdf: o erro e sempre JSON
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON).body(ErroDto(e.message!!, ""))
}
