package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.comercial.troca.PreviaDivergenteException
import br.andrew.sap.services.comercial.troca.PreviaTroca
import br.andrew.sap.services.comercial.troca.TrocaContratoService
import br.andrew.sap.services.security.liberacao.LiberacaoIndisponivelException
import br.andrew.sap.services.security.liberacao.LiberacaoNecessariaException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Troca de produtos do contrato de venda futura.
 *
 *  - POST troca/previa  roda a troca inteira sem gravar: frete atual e novo com a base de cada parte,
 *    diferencas, boletos a devolver e a emitir, liberacoes exigidas, erros e avisos;
 *  - POST troca         mesma regra, grava. Recusa (409) se a previa tiver erro ou faltar liberacao,
 *    e (409, codigo PREVIA_DIVERGENTE, com a previa nova) se o recalculo dentro da trava nao bater
 *    com a previaEsperada que o vendedor confirmou.
 */
@RestController
@RequestMapping("contrato-venda-futura")
class TrocaContratoController(val trocaService: TrocaContratoService) {

    @PostMapping("troca/previa")
    fun previa(@RequestBody pedido: PedidoTroca, auth: Authentication): PreviaTroca =
        trocaService.previa(pedido, LiberacaoContratoController.solicitante(auth))

    @PostMapping("troca")
    fun troca(@RequestBody pedido: PedidoTroca, auth: Authentication): List<BatchResponse> =
        trocaService.executar(pedido, LiberacaoContratoController.solicitante(auth))

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))

    @ExceptionHandler(IllegalStateException::class)
    fun conflito(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("mensagem" to e.message))

    @ExceptionHandler(LiberacaoNecessariaException::class)
    fun necessaria(e: LiberacaoNecessariaException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("mensagem" to e.message, "liberacoesNecessarias" to e.regras.map { it.name }))

    @ExceptionHandler(PreviaDivergenteException::class)
    fun divergente(e: PreviaDivergenteException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("mensagem" to e.message, "codigo" to "PREVIA_DIVERGENTE", "previa" to e.previa))

    @ExceptionHandler(LiberacaoIndisponivelException::class)
    fun indisponivel(e: LiberacaoIndisponivelException) =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(mapOf("mensagem" to e.message))
}
