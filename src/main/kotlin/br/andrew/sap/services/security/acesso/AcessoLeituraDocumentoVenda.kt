package br.andrew.sap.services.security.acesso

import br.andrew.sap.model.authentication.User

/**
 * Quem ve um documento de venda (decisao do usuario de 2026-12-28): admin; o vendedor dono, em qualquer filial; vendedor_admin, os
 * papeis da venda futura e vendedor_viewer nas filiais deles. Quem ve pode imprimir o boleto; agir no documento tem regra propria.
 * O mesmo recorte da lista de contratos.
 */
object AcessoLeituraDocumentoVenda {
    fun vendedorDaCarteira(usuario: User): Int? = usuario.codigoVendedor()
        ?.takeIf { it > 0 && usuario.roles.any { papel -> papel == "vendedor" || papel == "vendedor_admin" } }

    fun pode(usuario: User, vendedor: Int?, filial: Int?): Boolean = usuario.isAdmin() ||
        (vendedor != null && vendedorDaCarteira(usuario) == vendedor) || (filial != null && filial in usuario.filiaisDeLeitura())
}
