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
 * O /contrato-venda-futura/devolver/{nota} antigo ("Cancelar Conciliacao": cancelava a conciliacao nota x
 * VFET e deixava a devolucao para o SAP) foi removido (decisao 2026-12-18). So fica o "Emitir devolucao"
 * (POST .../{contrato}/entregas/{nota}/devolucoes) para vf_devolucao_entrega.
 */
class DevolverEntregaRulesTest {
    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
    private fun usuario(vararg roles: String) =
        User("60", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())

    @Test
    fun `o fluxo antigo nao tem mais regra`() {
        listOf("vf_devolucao_entrega", "vendedor", "vendedor_admin", "cobranca").forEach {
            assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/devolver/270040", "post", usuario(it)), it)
        }
    }

    @Test
    fun `emitir devolucao continua com o papel de devolucao`() {
        val url = "/contrato-venda-futura/658/entregas/270040/devolucoes"
        assertTrue(autorizacao.isAuthorized(url, "post", usuario("vf_devolucao_entrega")))
        assertFalse(autorizacao.isAuthorized(url, "post", usuario("vendedor")))
    }
}
