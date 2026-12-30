package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.LeiturasContratoNoPrazo
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.devolucao.DevolucaoEntregaVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.v2.DisponibilidadeDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.ItensDevolucao
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("contrato-venda-futura")
class ItensDevolucaoEntregaController(private val disponibilidade: DisponibilidadeDevolucaoEntrega,
    private val leituras: LeiturasContratoNoPrazo) {
    @GetMapping("/{contrato}/entregas/{nota}/devolucao/itens")
    fun itens(@PathVariable contrato: Int, @PathVariable nota: Int, auth: Authentication): ItensDevolucao {
        if (!DevolucaoEntregaVendaFuturaService.podeEmitir(auth))
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        val usuario = auth as User
        return leituras.contrato("itens-devolucao", contrato, listOf(nota, LeiturasContratoNoPrazo.recorte(usuario))) {
            disponibilidade.consultar(contrato, nota, usuario)
        }
    }
}
