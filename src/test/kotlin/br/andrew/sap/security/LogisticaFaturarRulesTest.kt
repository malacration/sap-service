package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.io.DefaultResourceLoader

class LogisticaFaturarRulesTest {

    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
    private fun usuario(vararg roles: String) =
        User("60", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())

    @Test
    fun `quem gera notas ve as linhas a gerar, sincroniza e consulta entregas pendentes`() {
        assertTrue(autorizacao.isAuthorized("/carregamento/generate-from-loading-order/7", "post", usuario("logistica_faturar")))
        assertTrue(autorizacao.isAuthorized("/carregamento/7/linhas-a-gerar", "get", usuario("logistica_faturar")))
        assertTrue(autorizacao.isAuthorized("/carregamento/7/sincronizar-notas", "post", usuario("logistica_faturar")))
        assertTrue(autorizacao.isAuthorized("/carregamento/7/entregas-pendentes", "get", usuario("logistica_faturar")))
    }

    @Test
    fun `logistica sem faturar nao ganha as rotas de geracao`() {
        assertFalse(autorizacao.isAuthorized("/carregamento/7/linhas-a-gerar", "get", usuario("logistica")))
        assertFalse(autorizacao.isAuthorized("/carregamento/7/sincronizar-notas", "post", usuario("logistica")))
    }
}
