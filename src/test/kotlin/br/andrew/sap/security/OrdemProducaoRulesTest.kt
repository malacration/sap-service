package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.io.DefaultResourceLoader

/**
 * Le o rules.yml de verdade. O lote e a validade da OP (PATCH no detalhe) sao do mesmo perfil que le a ordem.
 */
class OrdemProducaoRulesTest {

    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")

    private fun usuario(vararg roles: String) =
        User("60", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())

    @Test
    fun `qualidade le e edita lote e validade da ordem`() {
        val u = usuario("qualidade")
        assertTrue(autorizacao.isAuthorized("/ordens-producao", "get", u))
        assertTrue(autorizacao.isAuthorized("/ordens-producao/14835", "get", u))
        assertTrue(autorizacao.isAuthorized("/ordens-producao/14835", "patch", u))
    }

    @Test
    fun `qualidade nao ganha outras escritas na ordem`() {
        val u = usuario("qualidade")
        assertFalse(autorizacao.isAuthorized("/ordens-producao", "patch", u))
        assertFalse(autorizacao.isAuthorized("/ordens-producao", "post", u))
        assertFalse(autorizacao.isAuthorized("/ordens-producao/14835", "post", u))
        assertFalse(autorizacao.isAuthorized("/ordens-producao/14835", "delete", u))
        assertFalse(autorizacao.isAuthorized("/ordens-producao/rastreio-lote/destino", "patch", u))
    }

    @Test
    fun `quem nao le a ordem nao edita`() {
        listOf("vendedor", "business_partner", "logistica", "cobranca").forEach { perfil ->
            assertFalse(autorizacao.isAuthorized("/ordens-producao/14835", "patch", usuario(perfil)), perfil)
        }
    }
}
