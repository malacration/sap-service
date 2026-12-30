package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.io.DefaultResourceLoader

/** Le o rules.yml de verdade: liberacao por codigo da troca de venda futura. */
class LiberacaoContratoRulesTest {

    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")

    private fun usuario(vararg roles: String) =
        User("60", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())

    @Test
    fun `quem troca pede, troca e descarta o codigo`() {
        listOf("vendedor", "vendedor_admin").forEach { papel ->
            val u = usuario(papel)
            assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/liberacao", "post", u), papel)
            assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/liberacao/solicitacao", "post", u), papel)
            assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/liberacao/FRETE_TROCA", "delete", u), papel)
            assertFalse(autorizacao.isAuthorized("/trava/otp", "get", u), "$papel nao gera codigo")
        }
    }

    @Test
    fun `papeis de liberacao geram codigo e listam so as regras permitidas`() {
        listOf("otp_frete_digitacao", "libera_inadimplencia_contrato", "libera_desconto_contrato", "liberacao_trava").forEach { papel ->
            val u = usuario(papel)
            assertTrue(autorizacao.isAuthorized("/trava/otp", "get", u), papel)
            assertTrue(autorizacao.isAuthorized("/trava/regras/permitidas", "get", u), papel)
            assertFalse(autorizacao.isAuthorized("/trava/regras", "post", u), "$papel nao edita o catalogo")
        }
    }

    @Test
    fun `papel sem relacao nao usa a liberacao`() {
        val u = usuario("cobranca")
        assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/658/liberacao", "post", u))
        assertFalse(autorizacao.isAuthorized("/trava/otp", "get", u))
    }
}
