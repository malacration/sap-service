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
import org.mockito.kotlin.verifyNoInteractions
import org.junit.jupiter.api.Assertions.assertTrue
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

    private fun grava(json: String) = mvc.perform(
        put("/relatorios/necessidade-producao/visoes/minha").principal(usuario).contentType(MediaType.APPLICATION_JSON).content(json)
    )

    private val calc = """{"id":"c_abcd1234","nome":"Saldo","formula":"{estoque} - {pedido}"%s}"""
    private fun comCasas(valor: String?) = calc.format(if (valor == null) "" else ",\"casas\":$valor")
    private val col = """[{"id":"estoque"},{"id":"c_abcd1234"}]"""

    @Test
    fun `elemento nulo em calculadas ou colunas e 400 visao_invalida, nunca 500`() {
        grava("""{"colunas":$col,"calculadas":[null]}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
            .andExpect(jsonPath("$.mensagem").value(org.hamcrest.Matchers.containsString("calculadas[0]")))
        grava("""{"colunas":[null,{"id":"estoque"}],"calculadas":[]}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
            .andExpect(jsonPath("$.mensagem").value(org.hamcrest.Matchers.containsString("colunas[0]")))
        grava("""{"colunas":null,"calculadas":[]}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
        verifyNoInteractions(repo)
    }

    @Test
    fun `casas so aceita inteiro 0 a 4 - fracao, texto, booleano e nulo sao 400 e ausente vale 2`() {
        for (ruim in listOf("4.9", "2.0", "\"3\"", "true", "null", "5", "-1", "99999999999")) {
            grava("""{"colunas":$col,"calculadas":[${comCasas(ruim)}]}""").andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.erro").value("visao_invalida"))
        }
        verifyNoInteractions(repo)

        for (corpo in listOf(comCasas(null), comCasas("4"))) {
            val resposta = grava("""{"colunas":$col,"calculadas":[$corpo]}""").andReturn().response
            assertEquals(200, resposta.status, resposta.contentAsString)
        }
        val captor = argumentCaptor<RelatorioVisao>()
        verify(repo, org.mockito.kotlin.times(2)).gravar(captor.capture(), eq(false))
        assertEquals(2, com.fasterxml.jackson.databind.ObjectMapper().readTree(captor.firstValue.U_Config)["calculadas"][0]["casas"].asInt())
        assertEquals(4, com.fasterxml.jackson.databind.ObjectMapper().readTree(captor.secondValue.U_Config)["calculadas"][0]["casas"].asInt())
    }

    @Test
    fun `id e nome enormes nao voltam na mensagem`() {
        val enorme = "x".repeat(5000)
        val r = grava("""{"colunas":[],"calculadas":[{"id":"$enorme","nome":"$enorme","formula":"1"}]}""").andExpect(status().isBadRequest).andReturn()
        assertTrue(r.response.contentAsString.length < 400, r.response.contentAsString.length.toString())
    }
}
