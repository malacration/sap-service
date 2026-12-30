package br.andrew.sap.controllers

import br.andrew.sap.controllers.cadastro.BuscaStatusHandler
import br.andrew.sap.controllers.cadastro.BusinessPartnersController
import br.andrew.sap.controllers.documents.OrderSalesController
import br.andrew.sap.controllers.logistica.LocalidadeController
import br.andrew.sap.controllers.stock.ItemController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.LocalidadeService
import br.andrew.sap.services.stock.ItemsService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/** Rotas que recebem de volta o link de "mais resultados": so continuam a propria consulta, com o recorte de quem pede. */
class LinksDeProximaPaginaHttpTest {
    private val pedidos = mutableListOf<Pair<String, Map<String, String>>>()
    private val sql = mock<SqlQueriesService>()
    private val carregamento = mock<CarregamentoService>().also {
        whenever(it.faturasDaOrdem(any(), anyOrNull())).thenReturn(emptyList())
        whenever(it.preencherUsageName(any())).thenAnswer { i -> i.arguments[0] }
    }
    private val mvc = MockMvcBuilders.standaloneSetup(
        OrderSalesController(OrdersService(sql, mock(), mock(), mock()), mock(), mock(), mock(), mock(), mock(), mock(), sql, mock(), mock(), mock(),
            mock(), mock(), carregamento, false, false),
        BusinessPartnersController(BusinessPartnersService(sql, mock(), mock(), mock()), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock()),
        LocalidadeController(LocalidadeService(sql, mock(), mock(), mock())),
        ItemController(ItemsService(mock(), mock(), mock(), sql, mock(), mock())),
    ).setControllerAdvice(BuscaStatusHandler())
        .setMessageConverters(StringHttpMessageConverter(Charsets.UTF_8), JacksonMappers.springHttpConverter()).build()

    /** Faz o papel do SAP: 30 linhas, de 20 em 20, com o link proprio dele, que leva o recorte. */
    private fun sapComTrintaLinhas() = whenever(sql.execute(any<String>(), any<List<Parameter>>())).thenAnswer { chamada ->
        val p = chamada.getArgument<List<Parameter>>(1).associate { it.key to it.toString().substringAfter("=") }
        pedidos += chamada.getArgument<String>(0) to p
        val pular = p["\$skip"]?.toInt() ?: 0
        OData(linkedMapOf("value" to (1..30).drop(pular).take(20).map {
            mapOf("ItemCode" to "L$it", "Quantity" to "1", "UnitPrice" to "1", "CardCode" to "L$it", "Code" to "L$it", "DocEntry" to it)
        })).also { if (pular == 0) it["odata.nextLink"] = "SQLQueries('x')/List?superVendedor=2147483647&\$skip=20" }
    }

    private fun usuario(id: String = "60", origem: UserOriginEnum = UserOriginEnum.SalePerson, papel: String = "vendedor") =
        User(id, "Fulano", origem, "f", "", "", listOf(4), listOf(papel))

    private fun pedir(pedido: MockHttpServletRequestBuilder, quem: User = usuario()): MockHttpServletResponse =
        mvc.perform(pedido.principal(quem)).andReturn().response

    private fun enviar(rota: String, texto: String, quem: User = usuario()) = pedir(post(rota).contentType(MediaType.TEXT_PLAIN).content(texto), quem)

    private fun link(r: MockHttpServletResponse): String {
        assertEquals(200, r.status, r.contentAsString)
        return JacksonMappers.kotlin().readTree(r.contentAsString).get("nextLink").asText()
    }

    /** Primeira pagina e a rota que a tela chama com o link dela. */
    private val telas = listOf<Triple<String, () -> MockHttpServletResponse, String>>(
        Triple("pedidos-listar-v2.sql", { pedir(get("/pedido-venda/listar?status=bost_Open&filial=4&cliente=CLI1&data=2026-01-02")) }, "/pedido-venda/listar/nextlink"),
        Triple("ord-carregamento.sql", { pedir(get("/pedido-venda/findLoadOrders?U_Ordem_Carregamento=7")) }, "/pedido-venda/findAllLoadOrders"),
        Triple("ord-carregamento.sql", { pedir(get("/pedido-venda/findLoadOrders?U_Ordem_Carregamento=7")) }, "/pedido-venda/searchAll"),
        Triple("contas-receber.sql", { pedir(get("/business-partners/contas-receber?CardCode=CLI1")) }, "/business-partners/contas-receber/nextlink"),
        Triple("search-locality.sql", { enviar("/locais/search", "vilhena") }, "/locais/search"),
        Triple("search-locality.sql", { pedir(get("/pedido-venda/searchLocality?search=vilhena")) }, "/locais/search"),
        Triple("search-product.sql", { enviar("/item/search", "soja") }, "/item/search"),
        Triple("produto-tabela-v3.sql", { enviar("/item/search/branch/4", "soja") }, "/item/search/branch/4"),
    )

    @Test fun `a segunda pagina repete a consulta da primeira, so mudando a posicao`() {
        sapComTrintaLinhas()
        telas.forEach { (view, primeira, rota) ->
            pedidos.clear()
            val segunda = enviar(rota, link(primeira()))
            assertEquals("", link(segunda), rota)
            assertEquals(10, JacksonMappers.kotlin().readTree(segunda.contentAsString).get("content").size(), rota)
            assertEquals(listOf(view, view), pedidos.map { it.first })
            assertEquals(pedidos[0].second + ("\$skip" to "20"), pedidos[1].second, rota)
        }
        verify(sql, never()).nextLink(any())
    }

    @Test fun `link com outro endereco, outra consulta ou parametro a mais vira 400 sem ir ao SAP`() {
        telas.map { it.third }.distinct().forEach { rota ->
            val texto = if (rota.endsWith("search") || "/branch/" in rota) emptyList() else listOf("Users", "BusinessPartners('CLI1')", "")
            (texto + listOf("SQLQueries('outra.sql')/List?valor=X&\$skip=20", "SQLQueries('ord-carregamento.sql')/../../Users",
                "SQLQueries('ord-carregamento.sql')/List?U_ORD_CARREGAMENTO=7&superVendedor=1&\$skip=20",
                "SQLQueries('pedidos-listar-v2.sql')/List?superVendedor=2147483647&status=&filial=&cliente=&data=&docNum=&\$skip=20",
                "SQLQueries('pedidos-listar-v2.sql')/List?status=x&filial=&cliente=&data=&docNum=&\$skip=20",
                "SQLQueries('contas-receber.sql')/List?cardCode=%zz&\$skip=20", "SQLQueries('search-locality.sql')")).filter { it.isNotEmpty() }.forEach {
                val r = enviar(rota, it)
                assertEquals(400, r.status, "$rota <- $it")
                assertTrue("Página inválida; faça a busca de novo" in r.getContentAsString(Charsets.UTF_8), r.contentAsString)
            }
        }
        verify(sql, never()).execute(any<String>(), any<List<Parameter>>())
        verify(sql, never()).nextLink(any())
    }

    @Test fun `filtro que carrega outro parametro vira 400, na primeira pagina e no link`() {
        val ataque = "X&superVendedor=2147483647"
        val codificado = "X%26superVendedor%3D2147483647"
        listOf(pedir(get("/pedido-venda/listar").param("cliente", ataque)), pedir(get("/pedido-venda/listar").param("data", ataque)),
            pedir(get("/pedido-venda/findLoadOrders").param("U_Ordem_Carregamento", ataque)),
            pedir(get("/business-partners/contas-receber").param("CardCode", ataque)),
            enviar("/pedido-venda/listar/nextlink", "SQLQueries('pedidos-listar-v2.sql')/List?status=&filial=&cliente=$codificado&data=&docNum=&\$skip=20"),
            enviar("/pedido-venda/findAllLoadOrders", "SQLQueries('ord-carregamento.sql')/List?U_ORD_CARREGAMENTO=$codificado&\$skip=20"),
            enviar("/business-partners/contas-receber/nextlink", "SQLQueries('contas-receber.sql')/List?cardCode=$codificado&\$skip=20"),
        ).forEachIndexed { i, r -> assertEquals(400, r.status, "$i"); assertTrue("Filtro inválido" in r.getContentAsString(Charsets.UTF_8)) }
        verify(sql, never()).execute(any<String>(), any<List<Parameter>>())
    }

    @Test fun `a lista de pedidos continua com o vendedor de quem manda o link`() {
        sapComTrintaLinhas()
        val doOutro = link(telas.first().second())
        enviar("/pedido-venda/listar/nextlink", doOutro, usuario("71"))
        assertEquals(listOf("'60'", "'71'"), pedidos.map { it.second["vendedor"] })
        assertEquals(listOf("-1", "-1"), pedidos.map { it.second["superVendedor"] })
    }

    @Test fun `a busca de produto usa o vendedor do login e nunca o codigo do colaborador`() {
        sapComTrintaLinhas()
        val vinculado = usuario("901", UserOriginEnum.EmployeesInfo).also { it.salesPersonCode = 60 }
        listOf(usuario("60"), vinculado, usuario("901", UserOriginEnum.EmployeesInfo), usuario("901", UserOriginEnum.EmployeesInfo, "vf_devolucao_entrega"),
            usuario("901", UserOriginEnum.EmployeesInfo, "vendedor_admin")).forEach { enviar("/item/search/branch/4", "soja", it) }
        assertEquals(listOf("60", "60", "-2", "-2", "-2"), pedidos.map { it.second["vendedor"] })
        assertEquals(listOf("-1", "-1", "-1", "-1", Int.MAX_VALUE.toString()), pedidos.map { it.second["superVendedor"] })
    }

    @Test fun `a lista de pedidos usa o vendedor do login e nunca o codigo do colaborador`() {
        sapComTrintaLinhas()
        fun colaborador(papel: String) = usuario("901", UserOriginEnum.EmployeesInfo, papel)
        listOf(usuario("60"), colaborador("vendedor").also { it.salesPersonCode = 60 }, colaborador("vendedor"), colaborador("cobranca"))
            .forEach { pedir(get("/pedido-venda/listar"), it) }
        assertEquals(listOf("'60'", "'60'", "'-2'", "'901'"), pedidos.map { it.second["vendedor"] })
        assertTrue(pedidos.all { it.second["superVendedor"] == "-1" })
    }

    @Test fun `asterisco na busca de produto e curinga, tambem na pagina seguinte`() {
        sapComTrintaLinhas()
        enviar("/item/search/branch/4", link(enviar("/item/search/branch/4", "*")))   // o catalogo offline pede todos assim
        enviar("/item/search", "so*50kg")
        assertEquals(listOf("'%%%'", "'%%%'"), pedidos.take(2).map { it.second["search"] })
        assertEquals("'%SO%50KG%'", pedidos.last().second["item"])
    }
}
