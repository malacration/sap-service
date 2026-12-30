package br.andrew.sap.controllers.sistema

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.cadastro.SalesPersonsService
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/** GET /me: aberto a quem esta logado, e so com os dados do proprio login. */
class MeuUsuarioTest {
    private val vendedores = mock<SalesPersonsService>()
    private val mvc = MockMvcBuilders.standaloneSetup(IndexController(mock(), mock(), mock(), mock(), vendedores)).build()
    private val regras = RegrasArquivoService(DefaultResourceLoader())
    private val filtro = RoleBasedAuthorizationFilter(regras, "")

    init {
        listOf(7 to "Ana", 8 to "Beto").forEach { (codigo, nome) ->
            whenever(vendedores.getById(codigo.toString()))
                .thenReturn(OData(linkedMapOf("value" to """{"SalesEmployeeCode":$codigo,"SalesEmployeeName":"$nome"}""")))
        }
    }

    private fun usuario(id: String, papel: String, origem: UserOriginEnum = UserOriginEnum.SalePerson, vendedor: Int? = null) =
        User(id, "Nome $id", origem, "login$id", "$id@x", "segredo", listOf(2), listOf(papel)).also { it.salesPersonCode = vendedor }

    @Test fun `vendedor e vendedor_admin acessam pelo rules e qualquer autenticado pela lista fixa`() {
        listOf("vendedor", "vendedor_admin").forEach { papel ->
            assertTrue(regras.get(papel).any { it.url == "/me" && it.actions == listOf("get") }, papel)
        }
        listOf("vendedor", "vendedor_admin", "vf_adiantamento", "sem_regra").forEach { papel ->
            assertTrue(filtro.isAuthorized("/me", "GET", usuario("7", papel)), papel)
            listOf("POST", "PUT", "PATCH", "DELETE").forEach { assertFalse(filtro.isAuthorized("/me", it, usuario("7", papel)), "$papel $it") }
            listOf("/me/8", "/mes", "/me/8/roles").forEach { assertFalse(filtro.isAuthorized(it, "GET", usuario("7", papel)), "$papel $it") }
        }
    }

    @Test fun `so devolve o proprio login, mesmo pedindo outro na requisicao`() {
        val corpo = mvc.perform(get("/me?id=8&userName=login8&salesPersonCode=8").header("X-User", "8").principal(usuario("7", "vendedor", vendedor = 7)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.id").value("7"))
            .andExpect(jsonPath("$.userName").value("login7"))
            .andExpect(jsonPath("$.emailAddress").value("7@x"))
            .andExpect(jsonPath("$.salesPersonCode").value(7))
            .andExpect(jsonPath("$.vendedor.salesEmployeeName").value("Ana"))
            .andReturn().response.contentAsString
        assertFalse(listOf("Beto", "login8", "8@x", "segredo").any { it in corpo }, corpo)
        verify(vendedores, never()).getById("8")
    }

    @Test fun `sem vendedor vinculado o codigo vem nulo e nenhum vendedor e lido`() {
        // o colaborador 8 tem o mesmo numero do vendedor Beto
        val corpo = mvc.perform(get("/me").principal(usuario("8", "vendedor_admin", UserOriginEnum.EmployeesInfo)))
            .andExpect(status().isOk).andExpect(jsonPath("$.vendedor").isEmpty).andExpect(jsonPath("$.salesPersonCode").isEmpty)
            .andReturn().response.contentAsString
        assertFalse("Beto" in corpo)
        verify(vendedores, never()).getById(any<String>())
        assertEquals(1, Regex("\"salesPersonCode\"").findAll(corpo).count())
    }
}
