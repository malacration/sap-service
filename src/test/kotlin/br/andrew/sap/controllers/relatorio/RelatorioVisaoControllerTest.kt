package br.andrew.sap.controllers.relatorio

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.relatorio.RelatorioVisao
import br.andrew.sap.services.relatorio.NecessidadeProducaoCatalogo
import br.andrew.sap.services.relatorio.RelatorioVisaoRepositorio
import br.andrew.sap.services.relatorio.RelatorioVisaoService
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.junit.jupiter.api.Assertions.assertEquals

class RelatorioVisaoControllerTest {
    private val repo = mock<RelatorioVisaoRepositorio>()
    private val service = RelatorioVisaoService(repo, listOf(NecessidadeProducaoCatalogo()), jacksonObjectMapper(), true)
    private val mvc = MockMvcBuilders.standaloneSetup(RelatorioVisaoController(service)).build()
    private val usuario = User("7", "Maria", UserOriginEnum.EmployeesInfo, "maria", bussinesPlace = listOf())

    @Test
    fun `relatorio desconhecido responde 404 nos tres verbos`() {
        mvc.perform(get("/relatorios/nada/visoes/minha").principal(usuario)).andExpect(status().isNotFound)
            .andExpect(jsonPath("$.erro").value("relatorio_desconhecido"))
        mvc.perform(put("/relatorios/nada/visoes/minha").principal(usuario).contentType(MediaType.APPLICATION_JSON).content("""{"colunas":[]}"""))
            .andExpect(status().isNotFound)
        mvc.perform(delete("/relatorios/nada/visoes/minha").principal(usuario)).andExpect(status().isNotFound)
    }

    @Test
    fun `get devolve catalogo, layout e salvo`() {
        mvc.perform(get("/relatorios/necessidade-producao/visoes/minha").principal(usuario))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.catalogo.id").value("necessidade-producao"))
            .andExpect(jsonPath("$.catalogo.campos[0].id").value("grupo"))
            .andExpect(jsonPath("$.catalogo.campos[0].tipo").value("TEXTO"))
            .andExpect(jsonPath("$.layout.v").value(1))
            .andExpect(jsonPath("$.layout.colunas[1].id").value("estoque"))
            .andExpect(jsonPath("$.salvo").value(false))
    }

    @Test
    fun `put grava com o dono origem e id do usuario autenticado e valida`() {
        mvc.perform(
            put("/relatorios/necessidade-producao/visoes/minha").principal(usuario).contentType(MediaType.APPLICATION_JSON)
                .content("""{"v":1,"colunas":[{"id":"estoque","visivel":true,"cor":"#112233"}],"calculadas":[]}""")
        ).andExpect(status().isOk)

        val captor = argumentCaptor<RelatorioVisao>()
        verify(repo).gravar(captor.capture(), eq(false))
        assertEquals("EmployeesInfo:7", captor.firstValue.U_Dono)
        assertEquals("Maria", captor.firstValue.U_DonoNome)

        mvc.perform(
            put("/relatorios/necessidade-producao/visoes/minha").principal(usuario).contentType(MediaType.APPLICATION_JSON)
                .content("""{"colunas":[{"id":"xyz"}]}""")
        ).andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
    }
}
