package br.andrew.sap.security

import br.andrew.sap.controllers.comercial.VinculoAdiantamentoController
import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.web.server.ResponseStatusException

/** rules.yml + the in-controller check of the advance actions (link/replace, return). */
class AdiantamentoContratoRulesTest {

    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")

    private fun usuario(vararg roles: String) =
        User("60", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())

    @Test
    fun `vf_adiantamento vincula e devolve, vendedor nao`() {
        val financeiro = usuario("vf_adiantamento")
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/adiantamentos/vincular", "post", financeiro))
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/adiantamento/6808/devolver", "post", financeiro))
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/adiantamentos/candidatos", "get", financeiro))
        listOf("vendedor", "vendedor_admin", "cobranca").forEach { papel ->
            val u = usuario(papel)
            assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/658/adiantamentos/vincular", "post", u), papel)
            assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/658/adiantamento/6808/devolver", "post", u), papel)
        }
    }

    @Test
    fun `controller barra o GET amplo do vendedor e aceita admin e o papel novo`() {
        assertThrows<ResponseStatusException> { VinculoAdiantamentoController.exigirPapelAdiantamento(usuario("vendedor")) }
        assertThrows<ResponseStatusException> { VinculoAdiantamentoController.exigirPapelAdiantamento(usuario("cobranca")) }
        assertDoesNotThrow { VinculoAdiantamentoController.exigirPapelAdiantamento(usuario("vf_adiantamento")) }
        assertDoesNotThrow { VinculoAdiantamentoController.exigirPapelAdiantamento(usuario("admin")) }
    }

    @Test
    fun `encerrar e do vendedor e do vendedor_admin, vf_adiantamento so emite`() {
        listOf("vendedor", "vendedor_admin").forEach { papel ->
            assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/encerrar", "post", usuario(papel)), papel)
            assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/encerramento/previa", "get", usuario(papel)), papel)
            assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/encerramento/operacoes/encerrar-658", "get", usuario(papel)), papel)
            assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/emissao-adiantamentos", "post", usuario(papel)), papel)
        }
        listOf("vf_adiantamento", "cobranca").forEach { papel ->
            assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/658/encerrar", "post", usuario(papel)), papel)
        }
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/emissao-adiantamentos", "post", usuario("vf_adiantamento")))
    }
}
