package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.LeiturasContratoNoPrazo
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.SobraAdiantamento
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/** Sobras de centavos de adiantamento do contrato (aba Pendentes de Baixa). Somente leitura, so admin. */
@RestController
@RequestMapping("contrato-venda-futura")
class SobraAdiantamentoVendaFuturaController(private val service: SobraAdiantamentoVendaFuturaService,
    private val leituras: LeiturasContratoNoPrazo) {

    @GetMapping("{idContrato}/sobras-adiantamento")
    fun sobras(@PathVariable idContrato: Int, auth: Authentication): List<SobraAdiantamento> {
        if (auth !is User || !auth.isAdmin())
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        return leituras.contrato("sobras-adiantamento", idContrato) { service.listarSobras(idContrato) }
    }
}
