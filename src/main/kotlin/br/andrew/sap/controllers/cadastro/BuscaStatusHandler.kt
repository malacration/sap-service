package br.andrew.sap.controllers.cadastro

import br.andrew.sap.controllers.handler.ErroDto
import br.andrew.sap.controllers.financeiro.PixController
import br.andrew.sap.controllers.documents.OrderSalesController
import br.andrew.sap.controllers.invent.NotaFiscalLoteController
import br.andrew.sap.controllers.logistica.LocalidadeController
import br.andrew.sap.controllers.stock.ItemController
import br.andrew.sap.services.comercial.PedidoRecusadoException
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler

/** Link de "mais resultados" ou filtro invalido: 400, e nao o 500 com alerta no Telegram do handler global. */
@ControllerAdvice(assignableTypes = [BusinessPartnersController::class, NotaFiscalLoteController::class, ItemController::class,
    LocalidadeController::class, OrderSalesController::class, PixController::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class BuscaStatusHandler {
    @ExceptionHandler(PedidoRecusadoException::class)
    fun recusado(e: PedidoRecusadoException): ResponseEntity<ErroDto> = ResponseEntity.badRequest().body(ErroDto(e.message ?: "", ""))
}
