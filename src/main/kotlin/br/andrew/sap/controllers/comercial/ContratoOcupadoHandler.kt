package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.ContratoOcupadoException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler

@ControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class ContratoOcupadoHandler {
    @ExceptionHandler(ContratoOcupadoException::class)
    fun ocupado(e: ContratoOcupadoException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("message" to (e.message ?: "Contrato ocupado")))
}
