package br.andrew.sap.services.relatorio

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.exceptions.SapGenericException
import br.andrew.sap.model.relatorio.RelatorioVisao
import br.andrew.sap.model.relatorio.RelatorioVisaoPreferencia
import br.andrew.sap.model.sap.sistema.ErrorMsg
import br.andrew.sap.model.sap.sistema.SapError
import br.andrew.sap.model.sap.sistema.SapMessage
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestTemplate

class RelatorioVisaoSapRepositorioTest {

    private fun repo(erro: Throwable) = object : RelatorioVisaoSapRepositorio(mock(), mock(), mock()) {
        var criou = 0
        override fun save(entry: RelatorioVisao): OData {
            criou++
            throw erro
        }
    }

    private fun sapError(codigo: String, texto: String) = SapGenericException(SapError(ErrorMsg(codigo, SapMessage("en-us", texto))))

    @Test
    fun `chave repetida do SAP no create vira excecao de duplicada`() {
        val original = sapError("-2035", "1320000140 - Duplicate key value")
        val ex = assertThrows<RelatorioVisaoDuplicadaException> { repo(original).criar(RelatorioVisao(Code = "c")) }
        assertTrue(ex.cause === original)
    }

    @Test
    fun `qualquer outro erro do SAP no create sobe como veio`() {
        val original = sapError("-1000", "Sessao expirada")
        val r = repo(original)
        val ex = assertThrows<SapGenericException> { r.criar(RelatorioVisao(Code = "c")) }
        assertTrue(ex === original)
        assertEquals(1, r.criou)
    }

    // ------------------------------------------------------------------ HTTP simulado (nenhuma requisicao sai da JVM)

    private val rest = RestTemplate()
    private val server = MockRestServiceServer.bindTo(rest).build()
    private val env = SapEnvrioment("http://sap.test", "user", "password", "companyDB")
    private val auth = mock<AuthService>().also { a ->
        whenever(a.executeWithValidSession<Any>(any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[1] as (Session) -> Any).invoke(Session("sess-1", "1000", 30))
        }
    }
    private val visoes = RelatorioVisaoSapRepositorio(env, rest, auth)
    private val prefs = RelatorioVisaoPadraoSapRepositorio(env, rest, auth)
    private val code = "0123456789abcdef0123456789abcd"

    private fun linhas(de: Int, ate: Int, visib: String = "U") =
        (de until ate).joinToString(",") { """{"Code":"c$it","Name":"V$it","U_Relatorio":"r","U_Dono":"d","U_Visib":"$visib","U_Versao":1}""" }

    private fun pagina(de: Int, ate: Int, proxima: String? = null) =
        """{"value":[${linhas(de, ate)}]${proxima?.let { ""","odata.nextLink":"$it"""" } ?: ""}}"""

    @Test
    fun `listarDoDono segue o odata nextLink ate acabar, mesmo com paginas pequenas, filtra por relatorio e dono e nao traz o U_Config`() {
        server.expect(requestTo(containsString("/REL_VISAO?")))
            .andExpect(requestTo(containsString("\$select=Code,Name,U_Relatorio,U_Dono,U_DonoNome,U_Visib,U_CopiaDe,U_Versao,U_Alterado")))
            .andExpect(requestTo(containsString("U_Relatorio%20eq%20'rel'%20and%20U_Dono%20eq%20'EmployeesInfo:7'")))
            .andExpect(method(HttpMethod.GET)).andExpect(header("Prefer", "odata.maxpagesize=200"))
            .andRespond(withSuccess(pagina(0, 3, "REL_VISAO?\$skip=3"), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO?\$skip=3"))
            .andRespond(withSuccess(pagina(3, 5, "REL_VISAO?\$skip=5"), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO?\$skip=5"))
            .andRespond(withSuccess(pagina(5, 6), MediaType.APPLICATION_JSON))

        val todas = visoes.listarDoDono("rel", "EmployeesInfo:7")

        server.verify()
        assertEquals((0 until 6).map { "c$it" }, todas.map { it.Code })
        assertTrue(todas.all { it.U_Config == null })
    }

    @Test
    fun `listarPublicas filtra por visibilidade U e respeita o teto sinalizando truncamento sem buscar mais paginas`() {
        server.expect(requestTo(containsString("U_Relatorio%20eq%20'rel'%20and%20U_Visib%20eq%20'U'")))
            .andRespond(withSuccess(pagina(0, 8, "REL_VISAO?\$skip=8"), MediaType.APPLICATION_JSON))

        val r = visoes.listarPublicas("rel", 5)

        server.verify()
        assertEquals(5, r.itens.size)
        assertTrue(r.truncada)
    }

    @Test
    fun `nextLink de outra origem ou fora de b1s v1 para a paginacao com erro e nenhuma requisicao extra (o cookie nao vai para la)`() {
        val maus = listOf(
            "http://evil.test/b1s/v1/REL_VISAO?\$skip=2",              // outro host
            "https://sap.test/b1s/v1/REL_VISAO?\$skip=2",              // outro esquema
            "http://sap.test:8080/b1s/v1/REL_VISAO?\$skip=2",          // outra porta
            "http://sap.test.evil.test/b1s/v1/REL_VISAO",              // host que apenas comeca igual
            "http://user:senha@sap.test/b1s/v1/REL_VISAO",             // credenciais embutidas
            "//evil.test/b1s/v1/REL_VISAO",                            // relativo ao esquema
            "/outra/api?\$skip=2",                                     // caminho fora de /b1s/v1/
            "../../outra/api",                                         // sobe para fora da base
            "REL_VISAO/../../../outra",                                // idem, escondido
            "http://sap.test/b1s/v2/REL_VISAO",                        // outra versao
        )
        for (mau in maus) {
            server.reset()
            server.expect(requestTo(containsString("/REL_VISAO?"))).andRespond(withSuccess(pagina(0, 2, mau), MediaType.APPLICATION_JSON))
            val ex = assertThrows<IllegalStateException> { visoes.listarDoDono("rel", "d") }
            assertTrue(ex.message!!.contains("fora do Service Layer"), mau)
            server.verify()   // so a primeira requisicao existiu: qualquer segunda teria estourado por nao ter expectativa
        }
    }

    @Test
    fun `nextLink valido relativo, com barra inicial e absoluto da mesma origem continuam seguidos`() {
        server.expect(requestTo(containsString("/REL_VISAO?"))).andRespond(withSuccess(pagina(0, 1, "REL_VISAO?\$skip=1"), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO?\$skip=1")).andRespond(withSuccess(pagina(1, 2, "/b1s/v1/REL_VISAO?\$skip=2"), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO?\$skip=2")).andRespond(withSuccess(pagina(2, 3, "http://sap.test/b1s/v1/REL_VISAO?\$skip=3"), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO?\$skip=3")).andRespond(withSuccess(pagina(3, 4), MediaType.APPLICATION_JSON))
        assertEquals(4, visoes.listarDoDono("rel", "d").size)
        server.verify()
    }

    @Test
    fun `nextLink ja percent-encoded vai como veio (sem %2520) e caractere cru e escapado uma unica vez`() {
        server.expect(requestTo(containsString("/REL_VISAO?")))
            .andRespond(withSuccess(pagina(0, 2, "REL_VISAO?\$filter=U_Relatorio%20eq%20%27rel%27&\$skip=2"), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO?\$filter=U_Relatorio%20eq%20%27rel%27&\$skip=2"))
            .andRespond(withSuccess(pagina(2, 3, "REL_VISAO?\$filter=U_Relatorio eq 'rel'&\$skip=3"), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO?\$filter=U_Relatorio%20eq%20'rel'&\$skip=3"))
            .andRespond(withSuccess(pagina(3, 4), MediaType.APPLICATION_JSON))

        val todas = visoes.listarDoDono("rel", "d")

        server.verify()
        assertEquals(4, todas.size)
    }

    @Test
    fun `uriSemReencode nao reescapa o percent e escapa so o ilegal`() {
        assertEquals("http://h/a?x=a%20b%27c", uriSemReencode("http://h/a?x=a%20b%27c").toString())
        assertEquals("http://h/a?x=a%20b'c", uriSemReencode("http://h/a?x=a b'c").toString())
        assertEquals("http://h/a?x=%C3%A7%20%25", uriSemReencode("http://h/a?x=ç %25").toString())
    }

    @Test
    fun `listarPublicas junta paginas ate o teto e nao marca truncada quando acaba sem passar dele`() {
        server.expect(requestTo(containsString("/REL_VISAO?"))).andRespond(withSuccess(pagina(0, 4, "REL_VISAO?\$skip=4"), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO?\$skip=4")).andRespond(withSuccess(pagina(4, 7), MediaType.APPLICATION_JSON))
        val r = visoes.listarPublicas("rel", 10)
        server.verify()
        assertEquals(7, r.itens.size)
        assertFalse(r.truncada)
    }

    @Test
    fun `buscar usa filtro com Code escapado e so aceita a linha com exatamente esse Code`() {
        server.expect(requestTo(containsString("\$filter=Code%20eq%20'$code'")))
            .andRespond(withSuccess("""{"value":[{"Code":"outro","Name":"x"},{"Code":"$code","Name":"certa"}]}""", MediaType.APPLICATION_JSON))
        assertEquals("certa", visoes.buscar(code)!!.Name)
        server.verify()
        server.reset()

        server.expect(requestTo(containsString("/REL_VISAO?")))
            .andRespond(withSuccess("""{"value":[{"Code":"outro","Name":"x"}]}""", MediaType.APPLICATION_JSON))
        assertNull(visoes.buscar(code))
        server.verify()
    }

    @Test
    fun `valor com aspas ou caractere estranho nunca chega ao filtro - falha antes de qualquer requisicao`() {
        for (ruim in listOf("x' or Code ne '", "a b", "a{b}", "a\"b", "")) {
            assertThrows<IllegalArgumentException> { visoes.buscar(ruim) }
            assertThrows<IllegalArgumentException> { visoes.listarDoDono("rel", ruim) }
            assertThrows<IllegalArgumentException> { visoes.listarDoDono(ruim, "d") }
            assertThrows<IllegalArgumentException> { visoes.atualizar(ruim, mapOf("U_Visib" to "U")) }
            assertThrows<IllegalArgumentException> { visoes.remover(ruim) }
            assertThrows<IllegalArgumentException> { prefs.buscar(ruim) }
        }
        server.verify()
        assertEquals("'a''b'", literalOData("a'b"))
        assertEquals("'x'' or Code ne '''", literalOData("x' or Code ne '"))
    }

    @Test
    fun `atualizar manda PATCH so com os campos pedidos`() {
        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO('$code')")).andExpect(method(HttpMethod.PATCH))
            .andExpect(content().json("""{"U_Config":"{}","U_Versao":4}""", true))
            .andRespond(withNoContent())
        visoes.atualizar(code, linkedMapOf("U_Config" to "{}", "U_Versao" to 4))
        server.verify()
    }

    @Test
    fun `preferencia - buscar exige o Code exato, atualizar manda so U_Visao e o caminho e o do REL_VISAO_PREF`() {
        server.expect(requestTo(containsString("/REL_VISAO_PREF?")))
            .andRespond(withSuccess("""{"value":[{"Code":"outro","U_Visao":"x"},{"Code":"$code","U_Visao":"SISTEMA"}]}""", MediaType.APPLICATION_JSON))
        assertEquals("SISTEMA", prefs.buscar(code)!!.U_Visao)
        server.verify()
        server.reset()

        server.expect(requestTo("http://sap.test/b1s/v1/REL_VISAO_PREF('$code')")).andExpect(method(HttpMethod.PATCH))
            .andExpect(content().json("""{"U_Visao":"$code"}""", true)).andRespond(withNoContent())
        prefs.atualizar(code, mapOf("U_Visao" to code))
        server.verify()
    }

    @Test
    fun `preferencia - chave repetida no create vira excecao de duplicada`() {
        val original = sapError("-2035", "1320000140 - Duplicate key value")
        val r = object : RelatorioVisaoPadraoSapRepositorio(mock(), mock(), mock()) {
            override fun save(entry: RelatorioVisaoPreferencia): OData = throw original
        }
        assertTrue(r.path().endsWith("/REL_VISAO_PREF"))
        assertTrue(assertThrows<RelatorioVisaoDuplicadaException> { r.criar(RelatorioVisaoPreferencia(Code = "c")) }.cause === original)
    }
}
