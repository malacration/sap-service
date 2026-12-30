package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EncerramentoContratoService
import br.andrew.sap.services.comercial.PreviaEncerramento
import br.andrew.sap.services.comercial.PreviaEncerramentoNoPrazo
import br.andrew.sap.services.comercial.operacao.ErroComCodigo
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/**
 * Encerrar (cancelar) o contrato de venda futura:
 *  - GET  {id}/encerramento/previa                 adiantamentos que serao devolvidos e o que impede (409 EM_ANDAMENTO se
 *                                                  demorar: repetir o GET recebe o resultado da mesma leitura);
 *  - POST {id}/encerrar                            202 + operacao (200 se ja concluida); repetir continua de onde parou;
 *  - GET  {id}/encerramento/operacoes/{operacao}   acompanhamento.
 */
@RestController
@RequestMapping("contrato-venda-futura")
class EncerramentoContratoController(
    private val encerramento: EncerramentoContratoService,
    private val contratos: ContratoVendaFuturaService,
    private val operacoes: ExecutorOperacoesVendaFutura,
    private val previas: PreviaEncerramentoNoPrazo,
) {
    @GetMapping("/{id}/encerramento/previa")
    fun previa(@PathVariable id: Int, auth: Authentication): PreviaEncerramento =
        previas.previa(id) { AcessoContratoVendaFutura.exigirEncerramento(contratos, id, auth) }

    @PostMapping("/{id}/encerrar")
    fun encerrar(@PathVariable id: Int, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        AcessoContratoVendaFutura.exigirEncerramento(contratos, id, auth)
        val solicitante = LiberacaoContratoController.solicitante(auth)
        // Contrato reaberto a mao no SAP depois de encerrado aqui: roda de novo em vez de responder "concluido".
        return VinculoAdiantamentoController.resposta(operacoes.iniciar(EncerramentoContratoService.operacao(id), TIPO, id,
            solicitante.nome, concluidaValida = { encerramento.encerrado(id) }) { encerramento.executar(id, solicitante) })
    }

    @GetMapping("/{id}/encerramento/operacoes/{operacao}")
    fun operacao(@PathVariable id: Int, @PathVariable operacao: String, auth: Authentication): OperacaoVendaFutura {
        AcessoContratoVendaFutura.exigirEncerramento(contratos, id, auth)
        return operacoes.consultar(operacao)?.takeIf { it.contrato == id && it.tipo == TIPO }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Operação não encontrada")
    }

    @ExceptionHandler(IllegalStateException::class)
    fun conflito(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("message" to e.message, "codigo" to (e as? ErroComCodigo)?.codigo).filterValues { it != null })

    companion object { const val TIPO = "ENCERRAMENTO_CONTRATO" }
}
