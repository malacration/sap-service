package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.ContratoRevisaoStatus
import br.andrew.sap.services.comercial.ResultadoRevisaoStatus
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.comercial.sanitizacao.*
import br.andrew.sap.services.odbc.OdbcException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("sanitizacao-contratos")
class SanitizacaoContratoController(
    private val service: SanitizacaoContratoService,
    private val status: StatusContratoVendaFuturaService,
) {
    @GetMapping("previa")
    fun previa(auth: Authentication): PreviaSanitizacao = service.previa(usuario(auth))

    @PostMapping("aplicar")
    fun aplicar(auth: Authentication, @RequestBody pedido: AplicarSanitizacao): ResultadoSanitizacao =
        service.aplicar(usuario(auth), pedido)

    /** Contratos entregue/concluido com devolucao ou nota cancelada cuja entrega nao fecha mais. */
    @GetMapping("status/previa")
    fun previaStatus(auth: Authentication): List<ContratoRevisaoStatus> {
        usuario(auth)
        return status.revisar()
    }

    /** Um contrato por chamada: a tela aplica em lote chamando um a um. Revalida pelo Service Layer. */
    @PostMapping("status/aplicar/{contrato}")
    fun aplicarStatus(auth: Authentication, @PathVariable contrato: Int): ResultadoRevisaoStatus {
        usuario(auth)
        return status.aplicar(contrato)
    }

    private fun usuario(auth: Authentication): String {
        if (auth !is User || !auth.isAdmin())
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        return "${auth.origin}:${auth.id}"
    }

    @ExceptionHandler(IllegalArgumentException::class, IllegalStateException::class)
    fun invalido(e: RuntimeException) = ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("mensagem" to e.message))

    @ExceptionHandler(OdbcException::class)
    fun odbc(e: OdbcException) = ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(mapOf("mensagem" to
        if (e.codigo == "resultado_truncado") "A consulta excedeu o limite de linhas. Nenhuma prévia incompleta será aplicada; contate o suporte." else e.message))
}
