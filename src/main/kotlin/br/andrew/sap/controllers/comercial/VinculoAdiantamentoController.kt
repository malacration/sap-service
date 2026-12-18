package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.DevolucaoAdiantamentoService
import br.andrew.sap.services.comercial.EqualizacaoTitulosVendaFuturaService
import br.andrew.sap.services.comercial.PreviaEqualizacao
import br.andrew.sap.services.comercial.PedidoVinculoAdiantamento
import br.andrew.sap.services.comercial.PreviaVinculoAdiantamento
import br.andrew.sap.services.comercial.VinculoAdiantamentoService
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
import br.andrew.sap.services.comercial.operacao.SituacaoOperacao
import br.andrew.sap.services.comercial.operacao.Submissao
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/**
 * Financial actions on the advances of a future-sale contract (role vf_adiantamento or admin):
 *
 *  - GET  {id}/adiantamentos/candidatos?substituir=1,2  preview: contract advances (which can be
 *    replaced and why not), customer/branch candidates with eligibility and reasons, balance;
 *  - POST {id}/adiantamentos/vincular  queues the link/replace (202 + operation; 200 when it is
 *    already done);
 *  - POST {id}/adiantamento/{docEntry}/devolver  queues the return of one open, unpaid advance
 *    (unlink + ORIN sequence "Cancelado" + audit), idempotent;
 *  - GET  {id}/adiantamentos/operacoes/{operacao}  state of any queued contract operation.
 *
 * rules.yml opens /contrato-venda-futura/ GETs to every salesperson, so the role is checked here too.
 */
@RestController
@RequestMapping("contrato-venda-futura")
class VinculoAdiantamentoController(
    private val vinculo: VinculoAdiantamentoService,
    private val operacoes: ExecutorOperacoesVendaFutura,
    private val devolucao: DevolucaoAdiantamentoService,
    private val equalizacao: EqualizacaoTitulosVendaFuturaService,
) {

    @GetMapping("/{id}/adiantamentos/candidatos")
    fun candidatos(
        @PathVariable id: Int,
        @RequestParam(required = false, defaultValue = "") substituir: List<Int>,
        auth: Authentication,
    ): PreviaVinculoAdiantamento {
        exigirPapelAdiantamento(auth)
        return vinculo.previa(id, substituir)
    }

    @PostMapping("/{id}/adiantamentos/vincular")
    fun vincular(@PathVariable id: Int, @RequestBody pedido: PedidoVinculoAdiantamento, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        exigirPapelAdiantamento(auth)
        val novo = requireNotNull(pedido.novoDocEntry) { "Informe o adiantamento novo" }
        requireNotNull(pedido.valorConferido) { "Informe o valor conferido na previa" }
        val solicitante = LiberacaoContratoController.solicitante(auth)
        return resposta(operacoes.iniciar(VinculoAdiantamentoService.operacao(id, novo), "VINCULO_ADIANTAMENTO", id, solicitante.nome) {
            vinculo.executar(id, pedido, solicitante)
        })
    }

    @PostMapping("/{id}/adiantamento/{docEntry}/devolver")
    fun devolver(@PathVariable id: Int, @PathVariable docEntry: Int, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        exigirPapelAdiantamento(auth)
        val solicitante = LiberacaoContratoController.solicitante(auth)
        return resposta(operacoes.iniciar(DevolucaoAdiantamentoService.operacao(id, docEntry), "DEVOLUCAO_ADIANTAMENTO", id, solicitante.nome) {
            devolucao.executar(id, docEntry, solicitante)
        })
    }

    /** Equalizar titulos financeiros: so admin (o papel vf_adiantamento nao basta). */
    @GetMapping("/{id}/adiantamentos/equalizacao/previa")
    fun previaEqualizacao(@PathVariable id: Int, auth: Authentication): PreviaEqualizacao {
        exigirAdmin(auth)
        return equalizacao.previa(id)
    }

    @PostMapping("/{id}/adiantamentos/equalizar")
    fun equalizar(@PathVariable id: Int, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        exigirAdmin(auth)
        val solicitante = LiberacaoContratoController.solicitante(auth)
        return resposta(operacoes.iniciar(EqualizacaoTitulosVendaFuturaService.operacao(id), "EQUALIZACAO_TITULOS", id, solicitante.nome) {
            equalizacao.executar(id, solicitante)
        })
    }

    private fun exigirAdmin(auth: Authentication) {
        if (auth !is User || !auth.isAdmin())
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Somente administrador pode equalizar os titulos financeiros.")
    }

    @GetMapping("/{id}/adiantamentos/operacoes/{operacao}")
    fun operacao(@PathVariable id: Int, @PathVariable operacao: String, auth: Authentication): OperacaoVendaFutura {
        exigirPapelAdiantamento(auth)
        val estado = operacoes.consultar(operacao)
        if (estado == null || estado.contrato != id) throw ResponseStatusException(HttpStatus.NOT_FOUND, "Operacao nao encontrada")
        return estado
    }

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("message" to e.message))

    @ExceptionHandler(IllegalStateException::class)
    fun conflito(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("message" to e.message))

    companion object {
        const val PAPEL = "vf_adiantamento"

        fun exigirPapelAdiantamento(auth: Authentication) {
            if (auth !is User || ("admin" !in auth.roles && PAPEL !in auth.roles))
                throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        }

        fun resposta(submissao: Submissao): ResponseEntity<OperacaoVendaFutura> =
            if (!submissao.nova && submissao.operacao.situacao == SituacaoOperacao.CONCLUIDO) ResponseEntity.ok(submissao.operacao)
            else ResponseEntity.status(HttpStatus.ACCEPTED).body(submissao.operacao)
    }
}
