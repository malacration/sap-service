package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.LeiturasContratoNoPrazo
import br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException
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

/** [assinatura] = a da previa que o admin confirmou (PreviaEqualizacao.assinatura). */
data class PedidoEqualizacao(val assinatura: String? = null)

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
    private val contratos: br.andrew.sap.services.comercial.ContratoVendaFuturaService,
    private val leituras: LeiturasContratoNoPrazo,
) {
    /** Papel e filial do contrato: o papel vf_adiantamento nao da acesso a contrato de outra filial. */
    private fun exigirAcesso(auth: Authentication, contrato: Int) {
        exigirPapelAdiantamento(auth)
        val usuario = auth as User
        if (usuario.isAdmin()) return
        val filial = contratos.getById(contrato).tryGetValue<br.andrew.sap.model.self.vendafutura.Contrato>().U_filial
        if (filial !in usuario.bussinesPlace)
            throw ResponseStatusException(HttpStatus.FORBIDDEN, usuario.recusaPorFilial("Você não tem acesso à filial deste contrato."))
    }


    @GetMapping("/{id}/adiantamentos/candidatos")
    fun candidatos(
        @PathVariable id: Int,
        @RequestParam(required = false, defaultValue = "") substituir: List<Int>,
        auth: Authentication,
    ): PreviaVinculoAdiantamento {
        return leituras.contrato("candidatos-adiantamento", id, substituir, autorizar = { exigirAcesso(auth, id) }) { vinculo.previa(id, substituir) }
    }

    @PostMapping("/{id}/adiantamentos/vincular")
    fun vincular(@PathVariable id: Int, @RequestBody pedido: PedidoVinculoAdiantamento, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        exigirAcesso(auth, id)
        val novo = requireNotNull(pedido.novoDocEntry) { "Informe o adiantamento novo" }
        requireNotNull(pedido.valorConferido) { "Informe o valor conferido na prévia" }
        val solicitante = LiberacaoContratoController.solicitante(auth)
        // Vinculo concluido nas ultimas 24 h e desfeito a mao no SAP: refaz em vez de responder "vinculado".
        return resposta(operacoes.iniciar(VinculoAdiantamentoService.operacao(id, novo, pedido.substituirDocEntries, pedido.valorConferido),
            "VINCULO_ADIANTAMENTO", id, solicitante.nome, concluidaValida = { vinculo.vinculado(id, novo) }) {
            vinculo.executar(id, pedido, solicitante)
        })
    }

    @PostMapping("/{id}/adiantamento/{docEntry}/devolver")
    fun devolver(@PathVariable id: Int, @PathVariable docEntry: Int, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        exigirAcesso(auth, id)
        val solicitante = LiberacaoContratoController.solicitante(auth)
        return resposta(operacoes.iniciar(DevolucaoAdiantamentoService.operacao(id, docEntry), "DEVOLUCAO_ADIANTAMENTO", id, solicitante.nome) {
            devolucao.executar(id, docEntry, solicitante)
        })
    }

    /** Equalizar titulos financeiros: so admin (o papel vf_adiantamento nao basta). */
    @GetMapping("/{id}/adiantamentos/equalizacao/previa")
    fun previaEqualizacao(@PathVariable id: Int, auth: Authentication): PreviaEqualizacao {
        exigirAdmin(auth)
        return leituras.contrato("previa-equalizacao", id) { equalizacao.previa(id) }
    }

    @PostMapping("/{id}/adiantamentos/equalizar")
    fun equalizar(@PathVariable id: Int, @RequestBody(required = false) pedido: PedidoEqualizacao?,
                  auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        exigirAdmin(auth)
        val solicitante = LiberacaoContratoController.solicitante(auth)
        return resposta(operacoes.iniciar(EqualizacaoTitulosVendaFuturaService.operacao(id, pedido?.assinatura), "EQUALIZACAO_TITULOS", id, solicitante.nome) {
            equalizacao.executar(id, solicitante, pedido?.assinatura)
        })
    }

    private fun exigirAdmin(auth: Authentication) {
        if (auth !is User || !auth.isAdmin())
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Somente administrador pode equalizar os títulos financeiros.")
    }

    @GetMapping("/{id}/adiantamentos/operacoes/{operacao}")
    fun operacao(@PathVariable id: Int, @PathVariable operacao: String, auth: Authentication): OperacaoVendaFutura {
        exigirAcesso(auth, id)
        return operacoes.doContrato(operacao, id)
    }

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("message" to e.message))

    @ExceptionHandler(ConsultaEmAndamentoException::class)
    fun emAndamento(e: ConsultaEmAndamentoException) = ConsultaEmAndamentoHandler.resposta(e)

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
