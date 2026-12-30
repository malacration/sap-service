package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.core.type.filter.AnnotationTypeFilter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.stereotype.Controller
import org.springframework.util.ClassUtils
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import org.springframework.web.util.ServletRequestPathUtils
import java.lang.reflect.Method

/**
 * O /contrato-venda-futura/devolver/{nota} antigo ("Cancelar Conciliacao": cancelava a conciliacao nota x
 * VFET e deixava a devolucao para o SAP) sai na proxima versao: o GET fica so enquanto o front de producao o usa, e
 * quem decide o acesso e o controller (AcessoContratoVendaFuturaTest). O fluxo novo e o "Emitir devolucao"
 * (POST .../{contrato}/entregas/{nota}/devolucoes) para vf_devolucao_entrega.
 *
 * O curinga do admin em rules.yml (todas as URLs) continua autorizando qualquer URL (de proposito, sem regra de
 * negacao contra ele); para o admin a garantia e que nenhum controller atende mais esse POST.
 */
class DevolverEntregaRulesTest {
    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
    private fun usuario(vararg roles: String) =
        User("60", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())
    private val urlAntiga = "/contrato-venda-futura/devolver/270040"

    /** Expoe o calculo do mapeamento que o Spring faz para cada metodo de controller. */
    private class Mapeamentos : RequestMappingHandlerMapping() {
        fun de(metodo: Method, tipo: Class<*>): RequestMappingInfo? = getMappingForMethod(metodo, tipo)
    }

    private fun handlersPara(metodoHttp: String, url: String): List<String> {
        val scanner = ClassPathScanningCandidateComponentProvider(false)
            .apply { addIncludeFilter(AnnotationTypeFilter(Controller::class.java)) }
        val controllers = scanner.findCandidateComponents("br.andrew.sap")
            .map { ClassUtils.forName(it.beanClassName!!, javaClass.classLoader) }
        assertTrue(controllers.any { it.simpleName == "ContratoVendaFuturaController" }, "varredura nao achou os controllers")
        val mapeamentos = Mapeamentos()
        val request = MockHttpServletRequest(metodoHttp, url)
        ServletRequestPathUtils.parseAndCache(request)
        return controllers.flatMap { tipo ->
            tipo.methods.mapNotNull { m ->
                mapeamentos.de(m, tipo)?.getMatchingCondition(request)?.let { "${tipo.simpleName}.${m.name}" }
            }
        }
    }

    @Test
    fun `POST do fluxo antigo negado pelas regras para papeis comuns e sem handler para o admin`() {
        listOf("vf_devolucao_entrega", "vendedor", "vendedor_admin", "cobranca").forEach {
            assertFalse(autorizacao.isAuthorized(urlAntiga, "post", usuario(it)), it)
        }
        // o admin passa pelas regras (curinga), mas o POST nao chega a nenhum controller (404)
        val handlers = handlersPara("POST", urlAntiga)
        assertTrue(handlers.isEmpty(), "POST $urlAntiga ainda e atendido por $handlers")
    }

    /** O GET amplo do rules.yml deixa todos estes papeis chegarem na rota: sem a checagem do controller, todos gravariam. */
    @Test
    fun `GET do fluxo antigo passa pelas regras e so o ContratoVendaFuturaController atende`() {
        listOf("vendedor", "vendedor_admin", "vf_adiantamento", "vf_devolucao_entrega", "admin").forEach {
            assertTrue(autorizacao.isAuthorized(urlAntiga, "get", usuario(it)), it)
        }
        assertEquals(listOf("ContratoVendaFuturaController.devolver"), handlersPara("GET", urlAntiga))
    }

    @Test
    fun `emitir devolucao continua com o papel de devolucao e tem handler`() {
        val url = "/contrato-venda-futura/658/entregas/270040/devolucoes"
        assertTrue(autorizacao.isAuthorized(url, "post", usuario("vf_devolucao_entrega")))
        assertFalse(autorizacao.isAuthorized(url, "post", usuario("vendedor")))
        // prova que a verificacao de handler acima enxerga os controllers de verdade
        assertTrue(handlersPara("POST", url).isNotEmpty())
    }

    @Test
    fun `previa com selecao e POST so para o papel de devolucao e o admin, e tem handler`() {
        val url = "/contrato-venda-futura/658/entregas/270040/devolucao/previa"
        assertTrue(autorizacao.isAuthorized(url, "post", usuario("vf_devolucao_entrega")))
        assertTrue(autorizacao.isAuthorized(url, "post", usuario("admin")))
        listOf("vendedor", "vendedor_admin", "cobranca").forEach { assertFalse(autorizacao.isAuthorized(url, "post", usuario(it)), it) }
        // so a previa: outros POST na mesma arvore continuam negados
        assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucao/itens", "post",
            usuario("vf_devolucao_entrega")))
        assertTrue(handlersPara("POST", url).isNotEmpty())
        assertTrue(handlersPara("GET", url).isEmpty())
    }
}
