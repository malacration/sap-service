package br.andrew.sap.services.cadastro

import br.andrew.sap.controllers.cadastro.BuscaStatusHandler
import br.andrew.sap.controllers.cadastro.BusinessPartnersController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.abstracts.SqlQueriesService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import br.andrew.sap.services.comercial.PedidoRecusadoException

/** "Mais resultados" da busca de clientes: o link volta pela tela e nao pode mudar de quem sao os clientes. */
class PaginaBuscaClienteTest {
    private val pedidos = mutableListOf<Map<String, String>>()
    private val sql = mock<SqlQueriesService>()
    private val service = BusinessPartnersService(sql, mock(), mock(), mock())
    private val prefixo = "SQLQueries('parceiro-full-search-text.sql')/List?"

    private fun usuario(papel: String = "vendedor") = User("60", "Fulano", UserOriginEnum.SalePerson, "f", "", "", listOf(4), listOf(papel))

    /** Faz o papel do SAP: [total] clientes, de 20 em 20, com o link proprio dele. */
    private fun sapCom(total: Int) = whenever(sql.execute(eq("parceiro-full-search-text.sql"), any<List<Parameter>>())).thenAnswer { chamada ->
        val p = chamada.getArgument<List<Parameter>>(1).associate { it.key to it.toString().substringAfter("=") }
        pedidos += p
        val pular = p["\$skip"]?.toInt() ?: 0
        OData(linkedMapOf("value" to (1..total).drop(pular).take(20).map { mapOf("CardCode" to "CLI$it") }))
            .also { if (total > pular + 20) it["odata.nextLink"] = "${prefixo}superVendedor=2147483647&valor='%X%'&vendedor='1'&\$skip=${pular + 20}" }
    }

    private fun todas(termo: String, buscar: (String) -> br.andrew.sap.infrastructure.odata.NextLink<br.andrew.sap.model.sap.partner.BusinessPartnerSlin>): List<String?> {
        var pagina = buscar(termo)
        val vistos = pagina.content.map { it.CardCode }.toMutableList()
        while (pagina.hasNext()) {
            assertTrue(pedidos.size < 10, "nao termina")
            pagina = buscar(pagina.nextLink)
            vistos += pagina.content.map { it.CardCode }
        }
        return vistos
    }

    @Test fun `todas as paginas levam o mesmo termo e o recorte de quem pede`() {
        sapCom(45)
        assertEquals((1..45).map { "CLI$it" }, todas("joão da*25% s/a") { service.fullSearchTextFallBack(it, usuario()) })
        assertEquals(listOf(null, "20", "40"), pedidos.map { it["\$skip"] })
        pedidos.forEach { assertEquals("'%JO_O DA%25% S/A%'", it["valor"]); assertEquals("-1", it["superVendedor"]); assertEquals("'60'", it["vendedor"]) }
        verify(sql, never()).nextLink(any())
    }

    @Test fun `CPF continua mascarado nas paginas seguintes`() {
        sapCom(30)
        todas("12345678901") { service.fullSearchTextFallBack(it, usuario()) }
        assertEquals(1, pedidos.map { it["valor"] }.toSet().size)
        assertTrue("." in pedidos[1].getValue("valor") && pedidos.size == 2)
    }

    @Test fun `a busca do lote de notas segue vendo todos os clientes, na primeira pagina e nas seguintes`() {
        sapCom(30)
        assertEquals(30, todas("fulano") { service.fullSearchTextTodosClientes(it, usuario("nota_fiscal_lote")) }.size)
        assertEquals(listOf(Int.MAX_VALUE.toString(), Int.MAX_VALUE.toString()), pedidos.map { it["superVendedor"] })
    }

    @Test fun `termo ou link que tenta trocar o recorte nao cria outro parametro`() {
        sapCom(1)
        val ataque = "x%'&superVendedor=2147483647&a='"
        service.fullSearchTextFallBack(ataque, usuario())
        service.fullSearchTextFallBack(prefixo + "valor=" + java.net.URLEncoder.encode(ataque, Charsets.UTF_8) + "&\$skip=20", usuario())
        pedidos.forEach {
            assertEquals("-1", it["superVendedor"]); assertEquals("'60'", it["vendedor"])
            assertTrue(it.getValue("valor").removeSurrounding("'").none { c -> c in "&'?#+" }, it["valor"])
        }
        assertEquals(2, pedidos.size)
    }

    private val invalidos = listOf("superVendedor=2147483647&valor='%25'&vendedor='1'&\$skip=20", "valor=X&\$skip=20&superVendedor=2147483647",
        "superVendedor=2147483647&valor=X&\$skip=20", "valor=X", "valor=X&\$skip=0", "valor=X&\$skip=-1", "valor=X&\$skip=99999999999", "valor=%zz&\$skip=20", "")

    @Test fun `link alterado e recusado sem ir ao SAP`() {
        invalidos.forEach { assertThrows<PedidoRecusadoException>(it) { service.fullSearchTextFallBack(prefixo + it, usuario()) } }
        assertThrows<PedidoRecusadoException> { service.fullSearchTextFallBack("SQLQueries('parceiro-full-search-text.sql')/../../Users", usuario()) }
        verifyNoInteractions(sql)
    }

    @Test fun `na rota o link alterado vira 400 com mensagem e o valido funciona`() {
        sapCom(30)
        val mvc = MockMvcBuilders.standaloneSetup(BusinessPartnersController(service, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock()))
            .setControllerAdvice(BuscaStatusHandler())
            .setMessageConverters(org.springframework.http.converter.StringHttpMessageConverter(Charsets.UTF_8), JacksonMappers.springHttpConverter()).build()
        fun buscar(texto: String) = mvc.perform(post("/business-partners/search").principal(usuario()).contentType(MediaType.TEXT_PLAIN).content(texto)).andReturn().response
        buscar(prefixo + invalidos.first()).let {
            assertEquals(400, it.status); assertTrue("Página inválida; faça a busca de novo" in it.getContentAsString(Charsets.UTF_8), it.contentAsString)
        }
        val link = JacksonMappers.kotlin().readTree(buscar("fulano").contentAsString).get("nextLink").asText()
        val segunda = buscar(link)
        assertEquals(200, segunda.status); assertTrue("CLI30" in segunda.contentAsString)
    }
}
