package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EnderecoEntregaDto
import br.andrew.sap.services.comercial.EnderecosEntregaContratoService
import br.andrew.sap.services.comercial.LeiturasContratoNoPrazo
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("contrato-venda-futura")
class EnderecosEntregaContratoController(
    private val service: EnderecosEntregaContratoService,
    private val contratos: ContratoVendaFuturaService,
    private val leituras: LeiturasContratoNoPrazo,
) {
    /** Quem ve e quem pode retirar (a regra do POST pedido-retirada). O cliente sai do contrato, nunca do pedido. */
    @GetMapping("/{id}/enderecos-entrega")
    fun enderecos(@PathVariable id: Int, auth: Authentication): List<EnderecoEntregaDto> {
        lateinit var contrato: Contrato
        return leituras.contrato("enderecos-entrega", id, autorizar = {
            contrato = contratos.getById(id).tryGetValue<Contrato>()
            AcessoContratoVendaFutura.exigirMovimentacao(contrato, auth)
        }) { service.listar(contrato) }
    }
}
