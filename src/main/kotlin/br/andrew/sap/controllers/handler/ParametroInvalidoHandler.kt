package br.andrew.sap.controllers.handler

import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

/**
 * Parametro da consulta que nao converte (ex.: idContrato=null): erro de quem chamou, 400 sem alerta no Telegram. O tratamento do
 * proprio controller continua valendo antes deste, e valor invalido no caminho da rota segue no tratamento geral.
 */
@ControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class ParametroInvalidoHandler(private val geral: ControllerAdviceExceptionHandler) {
    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun invalido(request: HttpServletRequest, e: MethodArgumentTypeMismatchException): ResponseEntity<ErroDto> {
        if (!e.parameter.hasParameterAnnotation(RequestParam::class.java)) return geral.handleException(request, e)
        // ha rota que declara application/pdf: o erro e sempre JSON
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(ErroDto("Valor inválido para o parâmetro '${e.name}'.", ""))
    }
}
