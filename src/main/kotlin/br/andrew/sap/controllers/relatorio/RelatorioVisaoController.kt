package br.andrew.sap.controllers.relatorio

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.relatorio.LayoutVisao
import br.andrew.sap.model.relatorio.VisaoResposta
import br.andrew.sap.services.relatorio.RelatorioVisaoException
import br.andrew.sap.services.relatorio.RelatorioVisaoService
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import org.springframework.http.HttpStatus
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*

/** Visao (colunas visiveis, ordem, cor) de cada usuario em qualquer relatorio que registre um catalogo. */
@RestController
@RequestMapping("relatorios/{relatorio}/visoes")
class RelatorioVisaoController(private val service: RelatorioVisaoService) {

    @GetMapping("minha")
    fun obter(@PathVariable relatorio: String, auth: Authentication): VisaoResposta =
        service.obter(relatorio, usuario(auth).let(::dono))

    @PutMapping("minha")
    fun salvar(@PathVariable relatorio: String, @RequestBody layout: LayoutVisao, auth: Authentication): VisaoResposta {
        val usuario = usuario(auth)
        return service.salvar(relatorio, dono(usuario), usuario.name, layout)
    }

    @DeleteMapping("minha")
    fun redefinir(@PathVariable relatorio: String, auth: Authentication): VisaoResposta =
        service.redefinir(relatorio, dono(usuario(auth)))

    private fun usuario(auth: Authentication): User =
        auth as? User ?: throw RelatorioVisaoException(HttpStatus.UNAUTHORIZED, "nao_autenticado", "Usuario nao identificado.")

    private fun dono(usuario: User) = "${usuario.origin}:${usuario.id}"

    /** JSON que nao vira LayoutVisao (elemento nulo, casas nao inteiro...): mesmo corpo de erro, apontando o campo. */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun onCorpoInvalido(ex: HttpMessageNotReadableException): ResponseEntity<Map<String, String?>> {
        val causa = ex.cause as? JsonMappingException
        val onde = causa?.path?.joinToString("") { if (it.fieldName != null) "." + it.fieldName else "[" + it.index + "]" }?.removePrefix(".")
        val detalhe = (causa as? MismatchedInputException)?.originalMessage?.takeIf { it.length <= 120 }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
            mapOf("erro" to "visao_invalida", "mensagem" to "Visao invalida" + (onde?.let { " em $it" } ?: "") + (detalhe?.let { ": $it" } ?: ".")),
        )
    }

    @ExceptionHandler(RelatorioVisaoException::class)
    fun onErro(ex: RelatorioVisaoException) = ResponseEntity
        .status(ex.status)
        .body(mapOf("erro" to ex.erro, "mensagem" to ex.message))
}
