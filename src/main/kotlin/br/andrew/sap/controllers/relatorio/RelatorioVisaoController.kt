package br.andrew.sap.controllers.relatorio

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.relatorio.AlteraVisao
import br.andrew.sap.model.relatorio.CopiaVisao
import br.andrew.sap.model.relatorio.LayoutVisao
import br.andrew.sap.model.relatorio.NovaVisao
import br.andrew.sap.model.relatorio.PadraoVisao
import br.andrew.sap.model.relatorio.VisaoCompleta
import br.andrew.sap.model.relatorio.VisaoInfo
import br.andrew.sap.model.relatorio.VisaoResposta
import br.andrew.sap.services.relatorio.Ator
import br.andrew.sap.services.relatorio.RelatorioVisaoException
import br.andrew.sap.services.relatorio.RelatorioVisaoService
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*

/**
 * Visoes (colunas visiveis, ordem, cor, calculadas) de cada usuario em qualquer relatorio que registre um catalogo.
 * Varias visoes nomeadas por usuario, privadas ou publicas; /minha e a visao padrao efetiva (e a API da fase 1).
 */
@RestController
@RequestMapping("relatorios/{relatorio}/visoes")
class RelatorioVisaoController(private val service: RelatorioVisaoService) {

    /** Header X-Visoes-Truncada: true quando ha mais visoes publicas do que o teto da listagem (o corpo continua sendo o array). */
    @GetMapping
    fun listar(@PathVariable relatorio: String, auth: Authentication): ResponseEntity<List<VisaoInfo>> {
        val lista = service.listar(relatorio, ator(auth))
        val resposta = ResponseEntity.ok()
        if (lista.truncada) resposta.header(HEADER_TRUNCADA, "true")
        return resposta.body(lista.itens)
    }

    @PostMapping
    fun criar(@PathVariable relatorio: String, @RequestBody corpo: NovaVisao, auth: Authentication): ResponseEntity<VisaoCompleta> =
        ResponseEntity.status(HttpStatus.CREATED)
            .body(service.criar(relatorio, ator(auth), corpo.nome, corpo.visibilidade, corpo.layout))

    @GetMapping("minha")
    fun minha(@PathVariable relatorio: String, auth: Authentication): VisaoResposta =
        service.minha(relatorio, ator(auth))

    @PutMapping("minha")
    fun salvarMinha(
        @PathVariable relatorio: String, @RequestBody layout: LayoutVisao,
        @RequestParam(required = false) code: String?, @RequestParam(required = false) versao: Int?, auth: Authentication,
    ): VisaoResposta = service.salvarMinha(relatorio, ator(auth), layout, code, versao)

    @DeleteMapping("minha")
    fun redefinirMinha(@PathVariable relatorio: String, auth: Authentication): VisaoResposta =
        service.redefinirMinha(relatorio, ator(auth))

    @PutMapping("padrao")
    fun definirPadrao(@PathVariable relatorio: String, @RequestBody corpo: PadraoVisao, auth: Authentication): VisaoResposta =
        service.definirPadrao(relatorio, ator(auth), corpo.visao)

    @GetMapping("{code}")
    fun obter(@PathVariable relatorio: String, @PathVariable code: String, auth: Authentication): VisaoCompleta =
        service.obter(relatorio, code, ator(auth))

    @PutMapping("{code}")
    fun alterar(@PathVariable relatorio: String, @PathVariable code: String, @RequestBody corpo: AlteraVisao, auth: Authentication): VisaoCompleta =
        service.alterar(relatorio, code, ator(auth), corpo.versao, corpo.nome, corpo.visibilidade, corpo.layout)

    @DeleteMapping("{code}")
    fun excluir(@PathVariable relatorio: String, @PathVariable code: String, auth: Authentication): ResponseEntity<Void> {
        service.excluir(relatorio, code, ator(auth))
        return ResponseEntity.noContent().build()
    }

    @PostMapping("{code}/copia")
    fun copiar(@PathVariable relatorio: String, @PathVariable code: String, @RequestBody corpo: CopiaVisao, auth: Authentication): ResponseEntity<VisaoCompleta> =
        ResponseEntity.status(HttpStatus.CREATED).body(service.copiar(relatorio, code, ator(auth), corpo.nome))

    companion object {
        const val HEADER_TRUNCADA = "X-Visoes-Truncada"
    }

    private fun usuario(auth: Authentication): User =
        auth as? User ?: throw RelatorioVisaoException(HttpStatus.UNAUTHORIZED, "nao_autenticado", "Usuario nao identificado.")

    /** Dono = "origem:id" do login; admin = o papel admin que as regras de acesso ja usam. */
    private fun ator(auth: Authentication): Ator = usuario(auth).let { Ator("${it.origin}:${it.id}", it.name, it.isAdmin()) }

    /** JSON que nao vira o corpo esperado (elemento nulo, casas nao inteiro, enum desconhecido...): mesmo corpo de erro, apontando o campo. */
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
