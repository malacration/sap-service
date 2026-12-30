package br.andrew.sap.controllers.autorizacao

import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.controllers.handler.ErroDto
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.services.autorizacao.AprovacaoIncertaException
import br.andrew.sap.services.autorizacao.AprovacaoNoRascunhoException
import br.andrew.sap.services.autorizacao.AutorizacaoService
import br.andrew.sap.services.autorizacao.AutorizacoesPendentes
import br.andrew.sap.services.autorizacao.AutorizadorService
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("autorizacao")
class AutorizacaoController(
    val service: AutorizacaoService,
    val autorizadorService: AutorizadorService,
    private val pendentes: AutorizacoesPendentes
) {

    /** Recusa por regra, decisao em andamento ou resultado incerto nao e falha: o handler global responderia 500 e alertaria no Telegram. */
    @ExceptionHandler(SituacaoRecusadaException::class, ContratoOcupadoException::class, AprovacaoIncertaException::class,
        AprovacaoNoRascunhoException::class, SapIndisponivelException::class)
    fun conflito(e: RuntimeException): ResponseEntity<ErroDto> = ResponseEntity.status(409).body(ErroDto(e.message ?: "Tente novamente", ""))

    /** Fila do usuario logado: so os pendentes que ele pode decidir. SAP lento = 409 EM_ANDAMENTO, e a tela consulta de novo. */
    @GetMapping("pendentes")
    fun getPendentes(auth: Authentication): List<Autorizacao> {
        return pendentes.de((auth as User).userName)
    }

    /** Historico completo, pra auditoria. Mesmo prazo e mesmo 409 da fila. */
    @GetMapping("")
    fun get(): List<Autorizacao> {
        return pendentes.historico()
    }

    @GetMapping("{id}")
    fun getById(@PathVariable id: Int): Autorizacao {
        return service.get(id)
    }

    @PostMapping("{id}/aprovar")
    fun aprovar(@PathVariable id: Int, auth: Authentication): ResponseEntity<Any> {
        val usuario = (auth as User).userName
        val autorizacao = service.get(id)
        if (!autorizadorService.podeAutorizar(autorizacao.U_motivo, usuario))
            return ResponseEntity.status(403).body("Você não está autorizado a decidir sobre o motivo '${autorizacao.U_motivo}'")
        return try { ResponseEntity.ok(service.aprovar(id, usuario)) } finally { pendentes.decidida() }
    }

    @PostMapping("{id}/rejeitar")
    fun rejeitar(@PathVariable id: Int, @RequestBody(required = false) observacao: String?, auth: Authentication): ResponseEntity<Any> {
        val usuario = (auth as User).userName
        val autorizacao = service.get(id)
        if (!autorizadorService.podeAutorizar(autorizacao.U_motivo, usuario))
            return ResponseEntity.status(403).body("Você não está autorizado a decidir sobre o motivo '${autorizacao.U_motivo}'")
        return try { ResponseEntity.ok(service.rejeitar(id, usuario, observacao)) } finally { pendentes.decidida() }
    }
}
