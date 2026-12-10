package br.andrew.sap.controllers.relatorio

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.relatorio.NecessidadeProducaoCatalogo
import br.andrew.sap.services.relatorio.PadroesEmMemoria
import br.andrew.sap.services.relatorio.RelatorioVisaoService
import br.andrew.sap.services.relatorio.RepositorioEmMemoria
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/** O MockMvc standalone usa o conversor Jackson padrao do Spring (o mesmo builder do app): o JSON e interpretado como em producao. */
class RelatorioVisaoControllerTest {
    private val repo = RepositorioEmMemoria()
    private val padroes = PadroesEmMemoria()
    private fun mvc(ativo: Boolean = true) = MockMvcBuilders.standaloneSetup(
        RelatorioVisaoController(RelatorioVisaoService(repo, padroes, listOf(NecessidadeProducaoCatalogo()), jacksonObjectMapper(), ativo))
    ).build()

    private val mvc = mvc()
    private val maria = User("7", "Maria", UserOriginEnum.EmployeesInfo, "maria", bussinesPlace = listOf())
    private val joao = User("8", "Joao", UserOriginEnum.EmployeesInfo, "joao", bussinesPlace = listOf())
    private val admin = User("9", "Admin", UserOriginEnum.EmployeesInfo, "admin", bussinesPlace = listOf(), roles = listOf("admin"))
    private val base = "/relatorios/necessidade-producao/visoes"
    private val json = ObjectMapper()

    private fun ResultActions.corpo() = json.readTree(andReturn().response.contentAsString)

    private fun req(u: User, metodo: String, caminho: String, corpo: String? = null): ResultActions {
        val b = when (metodo) {
            "GET" -> get(caminho); "POST" -> post(caminho); "PUT" -> put(caminho); else -> delete(caminho)
        }.principal(u)
        if (corpo != null) b.contentType(MediaType.APPLICATION_JSON).content(corpo)
        return mvc.perform(b)
    }

    private val col = """[{"id":"estoque"},{"id":"c_abcd1234"}]"""
    private val layout = """{"v":1,"colunas":[{"id":"estoque","visivel":false}],"calculadas":[]}"""

    private fun criaPublica(u: User = maria, nome: String = "Publica"): String =
        req(u, "POST", base, """{"nome":"$nome","visibilidade":"PUBLICA","layout":$layout}""").andExpect(status().isCreated).corpo()["visao"]["code"].asText()

    // ------------------------------------------------------------------ fase 1 (/minha)

    @Test
    fun `relatorio desconhecido responde 404 em todos os verbos`() {
        mvc.perform(get("/relatorios/nada/visoes/minha").principal(maria)).andExpect(status().isNotFound)
            .andExpect(jsonPath("$.erro").value("relatorio_desconhecido"))
        mvc.perform(put("/relatorios/nada/visoes/minha").principal(maria).contentType(MediaType.APPLICATION_JSON).content("""{"colunas":[]}""")).andExpect(status().isNotFound)
        mvc.perform(delete("/relatorios/nada/visoes/minha").principal(maria)).andExpect(status().isNotFound)
        mvc.perform(get("/relatorios/nada/visoes").principal(maria)).andExpect(status().isNotFound)
        mvc.perform(post("/relatorios/nada/visoes").principal(maria).contentType(MediaType.APPLICATION_JSON).content("""{"nome":"x"}""")).andExpect(status().isNotFound)
    }

    @Test
    fun `get minha devolve catalogo, layout, salvo, visao nula e aviso nulo`() {
        req(maria, "GET", "$base/minha")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.catalogo.id").value("necessidade-producao"))
            .andExpect(jsonPath("$.catalogo.campos[0].id").value("grupo"))
            .andExpect(jsonPath("$.catalogo.campos[0].tipo").value("TEXTO"))
            .andExpect(jsonPath("$.layout.v").value(1))
            .andExpect(jsonPath("$.layout.colunas[1].id").value("estoque"))
            .andExpect(jsonPath("$.salvo").value(false))
            .andExpect(jsonPath("$.visao").doesNotExist())
            .andExpect(jsonPath("$.aviso").doesNotExist())
    }

    @Test
    fun `put minha grava com o dono origem e id do usuario autenticado e valida`() {
        req(maria, "PUT", "$base/minha", """{"v":1,"colunas":[{"id":"estoque","visivel":true,"cor":"#112233"}],"calculadas":[]}""")
            .andExpect(status().isOk).andExpect(jsonPath("$.salvo").value(true)).andExpect(jsonPath("$.visao.nome").value("Minha visualização"))
        val e = repo.linhas.values.single()
        assertEquals("EmployeesInfo:7", e.U_Dono)
        assertEquals("Maria", e.U_DonoNome)

        req(maria, "PUT", "$base/minha", """{"colunas":[{"id":"xyz"}]}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
    }

    // ------------------------------------------------------------------ visoes nomeadas

    @Test
    fun `fluxo completo - criar, listar, ler, editar, copiar, padrao e apagar`() {
        val criada = req(maria, "POST", base, """{"nome":"  Producao  ","visibilidade":"PUBLICA","layout":$layout}""")
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.visao.nome").value("Producao"))
            .andExpect(jsonPath("$.visao.visibilidade").value("PUBLICA"))
            .andExpect(jsonPath("$.visao.minha").value(true))
            .andExpect(jsonPath("$.visao.podeEditar").value(true))
            .andExpect(jsonPath("$.visao.versao").value(1))
            .andExpect(jsonPath("$.catalogo.id").value("necessidade-producao"))
            .andExpect(jsonPath("$.layout.colunas[?(@.id=='estoque')].visivel").value(false))
            .corpo()
        val code = criada["visao"]["code"].asText()

        req(joao, "GET", base).andExpect(status().isOk)
            .andExpect(jsonPath("$[0].code").value(code))
            .andExpect(jsonPath("$[0].dono").value("EmployeesInfo:7"))
            .andExpect(jsonPath("$[0].donoNome").value("Maria"))
            .andExpect(jsonPath("$[0].minha").value(false))
            .andExpect(jsonPath("$[0].podeEditar").value(false))
            .andExpect(jsonPath("$[0].padrao").value(false))
            .andExpect(jsonPath("$[0].layout").doesNotExist())
        req(joao, "GET", "$base/$code").andExpect(status().isOk).andExpect(jsonPath("$.visao.nome").value("Producao"))

        req(joao, "PUT", "$base/padrao", """{"visao":"$code"}""").andExpect(status().isOk)
            .andExpect(jsonPath("$.visao.code").value(code)).andExpect(jsonPath("$.visao.padrao").value(true))

        req(maria, "PUT", "$base/$code", """{"versao":1,"nome":"Producao v2","layout":{"colunas":[{"id":"pedido","visivel":false}]}}""")
            .andExpect(status().isOk).andExpect(jsonPath("$.visao.versao").value(2)).andExpect(jsonPath("$.visao.nome").value("Producao v2"))
        req(joao, "GET", "$base/minha").andExpect(jsonPath("$.visao.versao").value(2))
            .andExpect(jsonPath("$.layout.colunas[0].id").value("pedido")).andExpect(jsonPath("$.aviso").doesNotExist())

        val copia = req(joao, "POST", "$base/$code/copia", """{"nome":"Minha copia"}""").andExpect(status().isCreated)
            .andExpect(jsonPath("$.visao.visibilidade").value("PRIVADA")).andExpect(jsonPath("$.visao.minha").value(true)).corpo()["visao"]["code"].asText()
        assertEquals(code, repo.linhas[copia]!!.U_CopiaDe)

        req(maria, "DELETE", "$base/$code").andExpect(status().isNoContent)
        req(joao, "GET", "$base/$code").andExpect(status().isNotFound).andExpect(jsonPath("$.erro").value("visao_inexistente"))
        req(joao, "GET", "$base/minha").andExpect(jsonPath("$.visao").doesNotExist()).andExpect(jsonPath("$.aviso").value(containsString("padrão do sistema")))
    }

    @Test
    fun `permissoes - 403 para privada de outro, 403 ao editar publica de outro, admin edita a publica e nao a privada`() {
        val privada = req(maria, "POST", base, """{"nome":"Privada","layout":$layout}""").andExpect(status().isCreated).corpo()["visao"]["code"].asText()
        val publica = criaPublica(maria)

        req(joao, "GET", "$base/$privada").andExpect(status().isForbidden).andExpect(jsonPath("$.erro").value("sem_permissao"))
        req(admin, "GET", "$base/$privada").andExpect(status().isForbidden)
        req(joao, "PUT", "$base/$publica", """{"versao":1,"nome":"Roubada"}""").andExpect(status().isForbidden)
        req(joao, "DELETE", "$base/$publica").andExpect(status().isForbidden)
        req(admin, "PUT", "$base/$publica", """{"versao":1,"visibilidade":"PRIVADA"}""").andExpect(status().isForbidden)
        req(admin, "PUT", "$base/$publica", """{"versao":1,"nome":"Pelo admin"}""").andExpect(status().isOk).andExpect(jsonPath("$.visao.podeEditar").value(true))
        req(admin, "DELETE", "$base/$privada").andExpect(status().isForbidden)
        req(admin, "DELETE", "$base/$publica").andExpect(status().isNoContent)
    }

    @Test
    fun `erros - versao conflitante 409, sem versao 400, nome repetido 409, enum desconhecido 400`() {
        val code = criaPublica()
        req(maria, "PUT", "$base/$code", """{"versao":1,"nome":"A"}""").andExpect(status().isOk)
        req(maria, "PUT", "$base/$code", """{"versao":1,"nome":"B"}""").andExpect(status().isConflict).andExpect(jsonPath("$.erro").value("versao_conflitante"))
        req(maria, "PUT", "$base/$code", """{"nome":"B"}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
        req(maria, "POST", base, """{"nome":"a","layout":$layout}""").andExpect(status().isConflict).andExpect(jsonPath("$.erro").value("nome_em_uso"))
        req(maria, "POST", base, """{"nome":"X","visibilidade":"SECRETA","layout":$layout}""").andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.erro").value("visao_invalida")).andExpect(jsonPath("$.mensagem").value(containsString("visibilidade")))
        req(maria, "PUT", "$base/padrao", """{"visao":"${"0".repeat(30)}"}""").andExpect(status().isNotFound)
        req(maria, "PUT", "$base/padrao", """{"visao":null}""").andExpect(status().isOk).andExpect(jsonPath("$.visao").doesNotExist())
    }

    @Test
    fun `flag desligada - lista vazia e escrita 409 com corpo de erro`() {
        val off = mvc(ativo = false)
        off.perform(get(base).principal(maria)).andExpect(status().isOk).andExpect(jsonPath("$.length()").value(0))
        off.perform(post(base).principal(maria).contentType(MediaType.APPLICATION_JSON).content("""{"nome":"x","layout":$layout}"""))
            .andExpect(status().isConflict).andExpect(jsonPath("$.erro").value("visao_desativada"))
    }

    // ------------------------------------------------------------------ revisao da fase 3

    @Test
    fun `listagem devolve o array e o header X-Visoes-Truncada so quando passa do teto de publicas`() {
        criaPublica(joao, "Uma")
        val r = req(maria, "GET", base).andExpect(status().isOk).andExpect(jsonPath("$.length()").value(1)).andReturn().response
        assertEquals(null, r.getHeader("X-Visoes-Truncada"))

        repeat(RelatorioVisaoService.MAX_PUBLICAS) { i ->
            val c = "%030x".format(i + 1)
            repo.linhas[c] = br.andrew.sap.model.relatorio.RelatorioVisao(c, "P$i", "necessidade-producao", "EmployeesInfo:8", "Joao", "U", null, 1, null, null)
        }
        val cheia = req(maria, "GET", base).andExpect(status().isOk).andReturn().response
        assertEquals("true", cheia.getHeader("X-Visoes-Truncada"))
        assertEquals(RelatorioVisaoService.MAX_PUBLICAS, json.readTree(cheia.contentAsString).size())
    }

    @Test
    fun `code que nao e 30 hex e 404 nas rotas de code e 400 no padrao, sem consultar o SAP`() {
        for (ruim in listOf("naoexiste", "x'%20or%20Code%20ne%20'", "A".repeat(30))) {
            req(maria, "GET", "$base/$ruim").andExpect(status().isNotFound).andExpect(jsonPath("$.erro").value("visao_inexistente"))
            req(maria, "DELETE", "$base/$ruim").andExpect(status().isNotFound)
            req(maria, "PUT", "$base/$ruim", """{"versao":1,"nome":"x"}""").andExpect(status().isNotFound)
            req(maria, "POST", "$base/$ruim/copia", """{"nome":"x"}""").andExpect(status().isNotFound)
        }
        req(maria, "PUT", "$base/padrao", """{"visao":"naoexiste"}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
        assertEquals(0, repo.consultas)
    }

    @Test
    fun `DELETE minha so volta ao padrao do sistema - a visao publica continua e quem a usa tambem`() {
        val code = criaPublica(maria, "Publica da Maria")
        req(maria, "PUT", "$base/padrao", """{"visao":"$code"}""").andExpect(status().isOk)
        req(joao, "PUT", "$base/padrao", """{"visao":"$code"}""").andExpect(status().isOk)

        req(maria, "DELETE", "$base/minha").andExpect(status().isOk).andExpect(jsonPath("$.visao").doesNotExist()).andExpect(jsonPath("$.aviso").doesNotExist())

        req(joao, "GET", "$base/minha").andExpect(jsonPath("$.visao.code").value(code)).andExpect(jsonPath("$.aviso").doesNotExist())
        req(joao, "GET", "$base/$code").andExpect(status().isOk)
    }

    @Test
    fun `PUT minha com padrao nomeado exige code e versao na query - 400 sem eles, 409 se o code for outro ou a versao velha`() {
        val nomeada = req(maria, "POST", base, """{"nome":"Nomeada","layout":$layout}""").andExpect(status().isCreated).corpo()["visao"]["code"].asText()
        req(maria, "PUT", "$base/padrao", """{"visao":"$nomeada"}""").andExpect(status().isOk)

        req(maria, "PUT", "$base/minha", layout).andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
        req(maria, "PUT", "$base/minha?versao=1", layout).andExpect(status().isBadRequest)
        req(maria, "PUT", "$base/minha?code=$nomeada", layout).andExpect(status().isBadRequest)
        req(maria, "PUT", "$base/minha?code=${"0".repeat(30)}&versao=1", layout).andExpect(status().isConflict).andExpect(jsonPath("$.erro").value("padrao_alterado"))
        req(maria, "PUT", "$base/minha?code=$nomeada&versao=9", layout).andExpect(status().isConflict).andExpect(jsonPath("$.erro").value("versao_conflitante"))
        req(maria, "PUT", "$base/minha?code=naoexiste&versao=1", layout).andExpect(status().isBadRequest)
        req(maria, "PUT", "$base/minha?code=$nomeada&versao=abc", layout).andExpect(status().isBadRequest)
        req(maria, "PUT", "$base/minha?code=$nomeada&versao=1", layout).andExpect(status().isOk)
            .andExpect(jsonPath("$.visao.versao").value(2)).andExpect(jsonPath("$.visao.code").value(nomeada))
    }

    @Test
    fun `CORS - o header X-Visoes-Truncada e exposto para a origem permitida`() {
        val cors = br.andrew.sap.infrastructure.security.CorsConfig(listOf("https://app.exemplo.com.br"))
        val comCors = MockMvcBuilders.standaloneSetup(RelatorioVisaoController(RelatorioVisaoService(repo, padroes, listOf(NecessidadeProducaoCatalogo()), jacksonObjectMapper(), true)))
            .addFilters<org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder>(
                org.springframework.web.filter.CorsFilter(
                    org.springframework.web.cors.UrlBasedCorsConfigurationSource().also { it.registerCorsConfiguration("/**", cors.getCorsConfig()) }
                )
            ).build()
        repeat(RelatorioVisaoService.MAX_PUBLICAS + 1) { i ->
            val c = "%030x".format(i + 1)
            repo.linhas[c] = br.andrew.sap.model.relatorio.RelatorioVisao(c, "P$i", "necessidade-producao", "EmployeesInfo:8", "Joao", "U", null, 1, null, null)
        }
        for (origem in listOf("https://app.exemplo.com.br", "http://localhost:4200")) {
            val r = comCors.perform(get(base).principal(maria).header("Origin", origem)).andExpect(status().isOk).andReturn().response
            assertEquals("true", r.getHeader("X-Visoes-Truncada"))
            assertTrue(r.getHeader("Access-Control-Expose-Headers")!!.split(",").map { it.trim() }.contains("X-Visoes-Truncada"), origem)
        }
    }

    // ------------------------------------------------------------------ validacao do JSON (fase 2)

    private fun grava(corpo: String) = req(maria, "PUT", "$base/minha", corpo)

    private val calc = """{"id":"c_abcd1234","nome":"Saldo","formula":"{estoque} - {pedido}"%s}"""
    private fun comCasas(valor: String?) = calc.format(if (valor == null) "" else ",\"casas\":$valor")

    @Test
    fun `elemento nulo em calculadas ou colunas e 400 visao_invalida, nunca 500`() {
        grava("""{"colunas":$col,"calculadas":[null]}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
            .andExpect(jsonPath("$.mensagem").value(containsString("calculadas[0]")))
        grava("""{"colunas":[null,{"id":"estoque"}],"calculadas":[]}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
            .andExpect(jsonPath("$.mensagem").value(containsString("colunas[0]")))
        grava("""{"colunas":null,"calculadas":[]}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
        req(maria, "POST", base, """{"nome":"x","layout":{"colunas":[null]}}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
        assertTrue(repo.linhas.isEmpty())
    }

    @Test
    fun `casas so aceita inteiro 0 a 4 - fracao, texto, booleano e nulo sao 400 e ausente vale 2`() {
        for (ruim in listOf("4.9", "2.0", "\"3\"", "true", "null", "5", "-1", "99999999999")) {
            grava("""{"colunas":$col,"calculadas":[${comCasas(ruim)}]}""").andExpect(status().isBadRequest).andExpect(jsonPath("$.erro").value("visao_invalida"))
        }
        assertTrue(repo.linhas.isEmpty())
        val primeira = grava("""{"colunas":$col,"calculadas":[${comCasas(null)}]}""").andReturn().response
        assertEquals(200, primeira.status, primeira.contentAsString)
        assertEquals(2, json.readTree(repo.linhas.values.single().U_Config)["calculadas"][0]["casas"].asInt(), "ausente vale 2")
        val code = repo.linhas.values.single().Code
        val segunda = req(maria, "PUT", "$base/minha?code=$code&versao=1", """{"colunas":$col,"calculadas":[${comCasas("4")}]}""").andReturn().response
        assertEquals(200, segunda.status, segunda.contentAsString)
        assertEquals(4, json.readTree(repo.linhas.values.single().U_Config)["calculadas"][0]["casas"].asInt())
    }

    @Test
    fun `id e nome enormes nao voltam na mensagem`() {
        val enorme = "x".repeat(5000)
        val r = grava("""{"colunas":[],"calculadas":[{"id":"$enorme","nome":"$enorme","formula":"1"}]}""").andExpect(status().isBadRequest).andReturn()
        assertTrue(r.response.contentAsString.length < 400, r.response.contentAsString.length.toString())
    }
}
