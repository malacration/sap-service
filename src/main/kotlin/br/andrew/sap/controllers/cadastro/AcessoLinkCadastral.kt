package br.andrew.sap.controllers.cadastro

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.partner.BusinessPartner
import org.springframework.security.core.Authentication

/**
 * Quem gera o link publico de atualizacao de um cliente (decisao do usuario de 2026-12-28): admin ou quem tem o papel proprio, em
 * qualquer cliente. O papel nao alarga o do vendedor: com ele, o vendedor gera so para a carteira, e o vendedor_admin tambem para os
 * clientes de uma filial dele.
 */
object AcessoLinkCadastral {
    const val PAPEL = "atualizacao_cadastral"

    fun exigir(cliente: BusinessPartner, auth: Authentication) {
        val usuario = auth as? User ?: throw LinkNaoPermitidoException()
        if (usuario.isAdmin()) return
        if (PAPEL !in usuario.roles) throw LinkNaoPermitidoException()
        if (usuario.roles.none { it == "vendedor" || it == "vendedor_admin" }) return
        val vendedor = usuario.codigoVendedor()
        val daCarteira = vendedor != null && vendedor == cliente.salesPersonCode
        val daFilial = "vendedor_admin" in usuario.roles && cliente.bpBranchAssignment.orEmpty()
            .any { it.DisabledForBP != Cancelled.tYES && it.bplid?.toIntOrNull() in usuario.bussinesPlace }
        if (!daCarteira && !daFilial) throw LinkNaoPermitidoException()
    }
}

class LinkNaoPermitidoException : RuntimeException("Você não tem permissão para gerar o link deste cliente.")
class ClienteNaoEncontradoException : RuntimeException("Cliente não encontrado.")
