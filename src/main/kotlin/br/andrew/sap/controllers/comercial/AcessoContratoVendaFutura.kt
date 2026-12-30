package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.server.ResponseStatusException

/**
 * Quem encerra o contrato e quem emite os adiantamentos dele (decisao do usuario de 2026-12-22): admin, em qualquer contrato;
 * o vendedor dono (U_vendedor); vendedor_admin, nos contratos da filial dele. A emissao aceita tambem o vf_adiantamento, na
 * filial dele. Retirada, troca (com as liberacoes dela) e localidade seguem a regra do encerramento; a previa segue a da acao.
 * Conferido aqui porque o rules.yml so conhece o papel, o GET /contrato-venda-futura/ dele e amplo e as rotas antigas gravam por GET.
 */
object AcessoContratoVendaFutura {
    fun exigirEncerramento(contratos: ContratoVendaFuturaService, id: Int, auth: Authentication): User =
        exigir(contratos, id, auth, setOf("vendedor_admin"))

    fun exigirEmissao(contratos: ContratoVendaFuturaService, id: Int, auth: Authentication): User =
        exigir(contratos, id, auth, setOf("vendedor_admin", VinculoAdiantamentoController.PAPEL))

    /** Retirada, troca (previa, liberacoes e gravacao) e localidade: a regra do encerramento, com o contrato que a rota ja leu. */
    fun exigirMovimentacao(contrato: Contrato, auth: Authentication): User = exigir(auth, setOf("vendedor_admin")) { contrato }

    /** A mesma regra, para a rota que so tem o numero do contrato (cotacao e pedido com U_venda_futura). O admin nao le o contrato. */
    fun exigirMovimentacao(contratos: ContratoVendaFuturaService, id: Int, auth: Authentication): User =
        exigir(contratos, id, auth, setOf("vendedor_admin"))

    /** A regra do encerramento, pelo contrato da nota (U_venda_futura). Nota sem contrato: so o admin. */
    fun exigirCancelamentoConciliacao(contratos: ContratoVendaFuturaService, nota: Invoice, auth: Authentication): User =
        exigir(contratos, nota.U_venda_futura, auth, setOf("vendedor_admin"))

    private fun exigir(contratos: ContratoVendaFuturaService, id: Int?, auth: Authentication, papeisDaFilial: Set<String>): User =
        exigir(auth, papeisDaFilial) {
            if (id == null || id <= 0) throw negado()
            contratos.getById(id).tryGetValue<Contrato>()
        }

    /** [ler] so roda para quem nao e admin. */
    private fun exigir(auth: Authentication, papeisDaFilial: Set<String>, ler: () -> Contrato): User {
        val usuario = auth as? User ?: throw negado()
        if (usuario.isAdmin()) return usuario
        val contrato = ler()
        val pelaFilial = usuario.roles.any { it in papeisDaFilial }
        if (!(pelaFilial && contrato.U_filial in usuario.bussinesPlace) && !dono(usuario, contrato))
            throw if (pelaFilial) AcessoContratoNegadoException(usuario.recusaPorFilial(AcessoContratoNegadoException.PADRAO)) else negado()
        return usuario
    }

    private fun dono(usuario: User, contrato: Contrato): Boolean {
        if (usuario.roles.none { it == "vendedor" || it == "vendedor_admin" }) return false
        val vendedor = usuario.codigoVendedor()
        return vendedor != null && vendedor == contrato.U_vendedor
    }

    private fun negado() = AcessoContratoNegadoException()
}

class AcessoContratoNegadoException(
    mensagem: String = PADRAO,
    status: HttpStatus = HttpStatus.FORBIDDEN,
) : ResponseStatusException(status, mensagem) {
    companion object {
        const val PADRAO = "Você não tem permissão para esta ação neste contrato."
    }
}
