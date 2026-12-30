package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.controllers.documents.OrderSalesController
import br.andrew.sap.controllers.documents.QuotationsController
import br.andrew.sap.controllers.handler.ErroDto
import br.andrew.sap.offline.OfflineQuotationController
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.operacao.OperacaoIndisponivelException
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.server.ResponseStatusException

/**
 * A recusa do [AcessoContratoVendaFutura] e 403 em qualquer controller, tambem nas rotas gerais de cotacao e pedido, que
 * ficam fora do [VendaFuturaStatusHandler] para os outros erros delas continuarem como estao.
 */
@ControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class AcessoContratoNegadoHandler {
    @ExceptionHandler(AcessoContratoNegadoException::class)
    fun negado(e: AcessoContratoNegadoException): ResponseEntity<ErroDto> =
        ResponseEntity.status(e.statusCode).body(ErroDto(e.reason ?: e.message, ""))
}

/** A situacao do contrato recusou a venda feita por uma rota geral: 409 com o motivo. Os outros erros delas continuam como estao. */
@ControllerAdvice(assignableTypes = [QuotationsController::class, OrderSalesController::class, OfflineQuotationController::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class VendaRecusadaPeloContratoHandler {
    @ExceptionHandler(SituacaoRecusadaException::class)
    fun recusada(e: SituacaoRecusadaException): ResponseEntity<ErroDto> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(ErroDto(e.message ?: "", ""))
}

/**
 * O handler global (Throwable) devolvia 500 e alertava no Telegram para os 403/404/503 de proposito destas telas.
 * So para os controllers da venda futura: nos outros o front pode depender do 500 de hoje.
 * O corpo continua o ErroDto (mensagem) que o front ja le.
 */
@ControllerAdvice(assignableTypes = [
    VinculoAdiantamentoController::class, DevolucaoEntregaVendaFuturaController::class,
    ItensDevolucaoEntregaController::class, ContratoVendaFuturaController::class,
    EmissaoAdiantamentosOperacaoController::class, EncerramentoContratoController::class,
    TrocaContratoController::class, LiberacaoContratoController::class,
    CorrecaoPendenciaController::class, DiagnosticoVendaFuturaController::class,
    SobraAdiantamentoVendaFuturaController::class, SanitizacaoContratoController::class,
    PreviaAdiantamentoController::class, EnderecosEntregaContratoController::class,
])
@Order(Ordered.HIGHEST_PRECEDENCE)
class VendaFuturaStatusHandler {
    @ExceptionHandler(ResponseStatusException::class)
    fun status(e: ResponseStatusException): ResponseEntity<ErroDto> =
        ResponseEntity.status(e.statusCode).body(ErroDto(e.reason ?: e.message, ""))

    @ExceptionHandler(RetiradaIncertaException::class)
    fun incerta(e: RetiradaIncertaException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("mensagem" to e.message, "codigo" to "RESULTADO_INCERTO"))

    @ExceptionHandler(SapIndisponivelException::class)
    fun sapIndisponivel(e: SapIndisponivelException) = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(mapOf("mensagem" to e.message, "codigo" to e.codigo))

    @ExceptionHandler(VinculoInterrompidoException::class)
    fun vinculoInterrompido(e: VinculoInterrompidoException) = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(mapOf("mensagem" to e.message, "codigo" to "RESULTADO_INCERTO"))

    @ExceptionHandler(OperacaoIndisponivelException::class)
    fun indisponivel(e: OperacaoIndisponivelException): ResponseEntity<ErroDto> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ErroDto(e.message ?: "Operação indisponível; tente novamente", ""))
}

/** A trava do contrato se perdeu com o vinculo da devolucao ja comecado: repetir termina o que faltou. */
class VinculoInterrompidoException(cause: Throwable) :
    RuntimeException("O vínculo da devolução parou no meio e parte dele pode já estar gravada. Tente novamente para terminar.", cause)
