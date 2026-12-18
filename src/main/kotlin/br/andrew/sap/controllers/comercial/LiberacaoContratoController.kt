package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import br.andrew.sap.services.security.liberacao.LiberacaoEmitida
import br.andrew.sap.services.security.liberacao.LiberacaoIndisponivelException
import br.andrew.sap.services.security.liberacao.LiberacaoNecessariaException
import br.andrew.sap.services.security.liberacao.Solicitante
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Liberacao por OTP + nonce das acoes do contrato de venda futura (ver LiberacaoContratoService).
 *
 *  - POST {docEntry}/liberacao/solicitacao  avisa os liberadores (Telegram) que ha um pedido;
 *  - POST {docEntry}/liberacao              troca o codigo do liberador por um nonce de uso unico;
 *  - DELETE {docEntry}/liberacao/{regra}    descarta o nonce ativo do usuario para aquela regra.
 *
 * O nonce volta so na resposta: o front guarda em memoria e manda na troca (campo `liberacoes`).
 */
@RestController
@RequestMapping("contrato-venda-futura")
class LiberacaoContratoController(
    val liberacaoService: LiberacaoContratoService,
    val contratoService: ContratoVendaFuturaService,
) {

    @PostMapping("{docEntry}/liberacao/solicitacao")
    fun solicitar(@PathVariable docEntry: Int, @RequestBody body: SolicitacaoLiberacaoDto, auth: Authentication) {
        val contrato = contratoService.getById(docEntry).tryGetValue<Contrato>()
        // mesma regra da listagem de contratos: vendedor so o proprio, admin/vendedor_admin todos
        val user = auth as? User
        if (user != null && user.superVendedor() == -1 && contrato.U_vendedor.toString() != user.id)
            throw org.springframework.web.server.ResponseStatusException(HttpStatus.FORBIDDEN, "Sem acesso a este contrato")
        liberacaoService.solicitar(docEntry, contrato.U_filial, body.regra ?: "", body.detalhe, solicitante(auth))
    }

    @PostMapping("{docEntry}/liberacao")
    fun trocarCodigo(@PathVariable docEntry: Int, @RequestBody body: TrocaCodigoDto, auth: Authentication): LiberacaoEmitida =
        liberacaoService.trocarCodigo(docEntry, body.regra ?: "", body.codigo, solicitante(auth))

    @DeleteMapping("{docEntry}/liberacao/{regra}")
    fun cancelar(@PathVariable docEntry: Int, @PathVariable regra: String, auth: Authentication) {
        liberacaoService.cancelar(docEntry, regra, solicitante(auth))
    }

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))

    @ExceptionHandler(IllegalStateException::class)
    fun conflito(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("mensagem" to e.message))

    @ExceptionHandler(LiberacaoNecessariaException::class)
    fun necessaria(e: LiberacaoNecessariaException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("mensagem" to e.message, "liberacoesNecessarias" to e.regras.map { it.name }))

    @ExceptionHandler(LiberacaoIndisponivelException::class)
    fun indisponivel(e: LiberacaoIndisponivelException) =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(mapOf("mensagem" to e.message))

    companion object {
        /** Mesmo id que amarra o nonce na emissao e no uso (troca). */
        fun solicitante(auth: Authentication): Solicitante {
            val user = auth as? User
            return if (user != null) Solicitante(user.id, user._name, user.origin.name, user.userName)
            else Solicitante(auth.name ?: "anonimo", auth.name ?: "anonimo", login = auth.name)
        }
    }
}

data class SolicitacaoLiberacaoDto(val regra: String? = null, val detalhe: String? = null)

data class TrocaCodigoDto(val regra: String? = null, val codigo: String? = null)
