package br.andrew.sap.services.stock

import br.andrew.sap.controllers.cadastro.BuscaStatusHandler
import br.andrew.sap.controllers.stock.ItemController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.comercial.PedidoRecusadoException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.net.URLEncoder

/** "Mais resultados" das buscas de produto: o link volta pela tela e nao pode abrir tabela de preco nem outra consulta do SAP. */
class PaginaBuscaProdutoTest {
    private val pedidos = mutableListOf<Pair<String, Map<String, String>>>()
    private val sql = mock<SqlQueriesService>()
    private val service = ItemsService(mock(), mock(), mock(), sql, mock(), mock())
    private val prefixo = "SQLQueries('produto-tabela-v3.sql')/List?"

    /** Faz o papel do SAP: [total] produtos, de 20 em 20, com o link proprio dele. */
    private fun sapCom(total: Int) = whenever(sql.execute(any<String>(), any<List<Parameter>>())).thenAnswer { chamada ->
        val p = chamada.getArgument<List<Parameter>>(1).associate { it.key to it.toString().substringAfter("=") }
        pedidos += chamada.getArgument<String>(0) to p
        val pular = p["\$skip"]?.toInt() ?: 0
        OData(linkedMapOf("value" to (1..total).drop(pular).take(20).map { mapOf("ItemCode" to "PA$it", "Quantity" to "1", "UnitPrice" to "1") }))
            .also { if (total > pular + 20) it["odata.nextLink"] = "${prefixo}superVendedor=2147483647&\$skip=${pular + 20}" }
    }

    private fun paraVenda(texto: String) = service.fullSearchText(texto, 60, 4)

    private fun todas(termo: String, buscar: (String) -> NextLink<Product>): List<String?> {
        var pagina = buscar(termo)
        val vistos = pagina.content.map { it.ItemCode }.toMutableList()
        while (pagina.hasNext()) {
            assertTrue(pedidos.size < 10, "nao termina")
            pagina = buscar(pagina.nextLink)
            vistos += pagina.content.map { it.ItemCode }
        }
        return vistos
    }

    @Test fun `todas as paginas levam o mesmo termo, o vendedor e a filial de quem pede`() {
        sapCom(45)
        assertEquals((1..45).map { "PA$it" }, todas("ração 25%", ::paraVenda))
        assertEquals(listOf(null, "20", "40"), pedidos.map { it.second["\$skip"] })
        pedidos.forEach { (view, p) ->
            assertEquals("produto-tabela-v3.sql", view)
            assertEquals(mapOf("search" to "'%RA__O 25%%'", "zero" to "0", "yes" to "'Y'", "vendedor" to "60", "branchId" to "4", "superVendedor" to "-1"),
                p - "\$skip")
        }
        verify(sql, never()).nextLink(any())
    }

    @Test fun `a busca geral de itens tambem pagina so na propria consulta`() {
        sapCom(30)
        assertEquals(30, todas("soja", service::fullItemSearch).size)
        pedidos.forEach { (view, p) -> assertEquals("search-product.sql", view); assertEquals(mapOf("item" to "'%SOJA%'", "zero" to "0"), p - "\$skip") }
        verify(sql, never()).nextLink(any())
    }

    @Test fun `texto que so contem o nome da consulta e termo de busca, nunca um endereco do SAP`() {
        sapCom(1)
        listOf("BusinessPartners?\$select=CardCode&x=SQLQueries('produto-tabela-v3.sql')", "x%'&superVendedor=2147483647&a='").forEach {
            paraVenda(it); paraVenda(prefixo + "search=" + URLEncoder.encode(it, Charsets.UTF_8) + "&\$skip=20")
        }
        service.fullItemSearch("Users?x=SQLQueries('search-product.sql')")
        assertEquals(5, pedidos.size)
        pedidos.forEach { (_, p) ->
            assertTrue((p["search"] ?: p.getValue("item")).removeSurrounding("'").none { it in "&'?#+" }, "$p")
            if ("search" in p) assertEquals("-1", p["superVendedor"])
        }
        verify(sql, never()).nextLink(any())
    }

    private val invalidos = listOf(prefixo + "superVendedor=2147483647&search='%25'&\$skip=20", prefixo + "search=X&\$skip=20&superVendedor=2147483647",
        prefixo + "search=X", prefixo + "search=X&\$skip=0", prefixo + "search=%zz&\$skip=20", "SQLQueries('produto-tabela.sql')/List?search=X&\$skip=20",
        "SQLQueries('produto-tabela-v3.sql')/../../Users", "SQLQueries('parceiro-full-search-text.sql')/List?valor=X&\$skip=20")

    @Test fun `link alterado e recusado sem ir ao SAP, nas duas buscas`() {
        invalidos.forEach {
            assertThrows<PedidoRecusadoException>(it) { paraVenda(it) }
            assertThrows<PedidoRecusadoException>(it) { service.fullItemSearch(it) }
        }
        verifyNoInteractions(sql)
    }

    @Test fun `nas rotas o link alterado vira 400 com mensagem`() {
        val mvc = MockMvcBuilders.standaloneSetup(ItemController(service)).setControllerAdvice(BuscaStatusHandler())
            .setMessageConverters(StringHttpMessageConverter(Charsets.UTF_8), JacksonMappers.springHttpConverter()).build()
        val usuario = User("60", "Fulano", UserOriginEnum.SalePerson, "f", "", "", listOf(4), listOf("vendedor"))
        listOf("/item/search/branch/4", "/item/search").forEach { rota ->
            val r = mvc.perform(post(rota).principal(usuario).contentType(MediaType.TEXT_PLAIN).content(invalidos.first())).andReturn().response
            assertEquals(400, r.status, rota)
            assertTrue("Página inválida; faça a busca de novo" in r.getContentAsString(Charsets.UTF_8), r.contentAsString)
        }
    }
}
