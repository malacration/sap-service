package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.EmissaoAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.PreviaEmissaoAdiantamento
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("contrato-venda-futura")
class PreviaAdiantamentoController(private val emissao: EmissaoAdiantamentoVendaFuturaService) {
    @GetMapping("/{id}/previa-emissao-adiantamentos")
    fun previa(@PathVariable id: Int): PreviaEmissaoAdiantamento = emissao.previa(id)
}
