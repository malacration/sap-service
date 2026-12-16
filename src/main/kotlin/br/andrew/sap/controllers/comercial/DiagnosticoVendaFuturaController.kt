package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.diagnostico.DiagnosticoVendaFutura
import br.andrew.sap.services.comercial.diagnostico.DiagnosticoVendaFuturaService
import br.andrew.sap.services.odbc.OdbcException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/**
 * Diagnostico somente leitura das causas C1-C8 do frete/boletos da troca de venda futura.
 * So admin, como a sanitizacao de contratos. Sem `contrato`, varre todos.
 */
@RestController
@RequestMapping("diagnostico-venda-futura")
class DiagnosticoVendaFuturaController(private val service: DiagnosticoVendaFuturaService) {

    @GetMapping
    fun diagnosticar(@RequestParam(required = false) contrato: Int?, auth: Authentication): DiagnosticoVendaFutura {
        if (auth !is User || !auth.isAdmin())
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Voce nao tem permissao para acessar este recurso.")
        return service.diagnosticar(contrato)
    }

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))

    @ExceptionHandler(OdbcException::class)
    fun odbc(e: OdbcException) = ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(mapOf("mensagem" to
        if (e.codigo == "resultado_truncado") "O diagnostico excedeu o limite de linhas; filtre por contrato." else e.message))
}
