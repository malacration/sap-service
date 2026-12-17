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
 * O /contrato-venda-futura/devolver/{nota} antigo cancela a conciliacao nota x VFET e marca a nota:
 * virou POST, so para vf_devolucao_entrega (e admin). O GET amplo de /contrato-venda-futura (curinga) do
 * vendedor nao chega mais nele (nao existe GET).
 */
class DevolverEntregaRulesTest {
    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
    private fun usuario(vararg roles: String) =
        User("60", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())
    private val url = "/contrato-venda-futura/devolver/270040"

    @Test
    fun `so o papel de devolucao e admin fazem o POST`() {
        assertTrue(autorizacao.isAuthorized(url, "post", usuario("vf_devolucao_entrega")))
        assertTrue(autorizacao.isAuthorized(url, "post", usuario("admin")))
        listOf("vendedor", "vendedor_admin", "cobranca").forEach {
            assertFalse(autorizacao.isAuthorized(url, "post", usuario(it)), "$it nao pode cancelar a conciliacao")
        }
    }
}
