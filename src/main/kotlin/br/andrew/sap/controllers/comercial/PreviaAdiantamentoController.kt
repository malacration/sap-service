package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.PreviaEmissaoAdiantamento
import br.andrew.sap.services.comercial.PreviaEmissaoNoPrazo
import br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("contrato-venda-futura")
class PreviaAdiantamentoController(
    private val previas: PreviaEmissaoNoPrazo,
    private val contratos: ContratoVendaFuturaService,
) {
    /** Mesmo acesso da emissao (POST {id}/emissao-adiantamentos). */
    @GetMapping("/{id}/previa-emissao-adiantamentos")
    fun previa(@PathVariable id: Int, auth: Authentication): PreviaEmissaoAdiantamento =
        previas.previa(id) { AcessoContratoVendaFutura.exigirEmissao(contratos, id, auth) }

    @ExceptionHandler(ConsultaEmAndamentoException::class)
    fun emAndamento(e: ConsultaEmAndamentoException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("message" to e.message, "codigo" to e.codigo))
}
