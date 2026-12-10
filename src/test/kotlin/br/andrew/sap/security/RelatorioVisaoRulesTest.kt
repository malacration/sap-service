package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.io.DefaultResourceLoader

/** Le o rules.yml de verdade: visao publica nunca libera a tela; so quem ja acessa a necessidade de producao usa as visoes. */
class RelatorioVisaoRulesTest {

    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
    private val base = "/relatorios/necessidade-producao/visoes"

    private fun usuario(vararg roles: String) = User("60", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())

    private val acoes = listOf(
        "get" to base, "post" to base,
        "get" to "$base/minha", "put" to "$base/minha", "delete" to "$base/minha",
        "put" to "$base/padrao",
        "get" to "$base/a1b2c3", "put" to "$base/a1b2c3", "delete" to "$base/a1b2c3",
        "post" to "$base/a1b2c3/copia",
    )

    @Test
    fun `producao e qualidade usam todas as rotas de visoes`() {
        for (perfil in listOf("producao", "qualidade")) {
            for ((metodo, caminho) in acoes) assertTrue(autorizacao.isAuthorized(caminho, metodo, usuario(perfil)), "$perfil $metodo $caminho")
        }
    }

    @Test
    fun `quem nao acessa a necessidade de producao nao usa nenhuma rota de visoes, nem para ler a publica`() {
        for (perfil in listOf("vendedor", "business_partner", "logistica", "cobranca")) {
            for ((metodo, caminho) in acoes) assertFalse(autorizacao.isAuthorized(caminho, metodo, usuario(perfil)), "$perfil $metodo $caminho")
        }
    }

    @Test
    fun `producao nao ganha outros verbos nas visoes`() {
        val u = usuario("producao")
        assertFalse(autorizacao.isAuthorized(base, "delete", u))
        assertFalse(autorizacao.isAuthorized("$base/a1b2c3", "post", u))
        assertFalse(autorizacao.isAuthorized("$base/a1b2c3/copia", "get", u))
        assertFalse(autorizacao.isAuthorized("$base/a1b2c3/copia/x", "post", u))
    }

    @Test
    fun `admin usa todas as rotas`() {
        for ((metodo, caminho) in acoes) assertTrue(autorizacao.isAuthorized(caminho, metodo, usuario("admin")), "admin $metodo $caminho")
    }
}
