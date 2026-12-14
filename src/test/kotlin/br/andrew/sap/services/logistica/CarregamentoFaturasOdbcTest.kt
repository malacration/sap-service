package br.andrew.sap.services.logistica

import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.fiscal.TaxNfeService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.OrderSales
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.web.client.RestTemplate

class CarregamentoFaturasOdbcTest {

    private val sql = SqlResource.carregar("odbc/carregamento-faturas.sql")

    private fun linha(baseLine: Int, openQty: String, retirada: String?, ordemAberta: Int?) = linkedMapOf<String, Any?>(
        "DocEntry" to 256990, "DocNum" to 1, "BaseLine" to baseLine, "OpenQty" to openQty, "QtdFatura" to "60", "PesoLinha" to "1500",
        "Retirada" to retirada, "OrdemAberta" to ordemAberta, "DocDate" to "2026-09-29T00:00", "U_LocalidadeS" to null,
        "Name" to null, "CityS" to "PORTO VELHO", "StateS" to "RO", "CardCode" to "CLI1", "ItemCode" to "PAC1",
    )

    @Test
    fun `parametros do sql batem com o mapa e varias localidades vao no IN`() {
        val mapa = CarregamentoService.parametrosFaturas("2026-01-01", "2026-12-31", 2, "5, 7", null)
        assertEquals(Regex(""":(\w+)""").findAll(sql).map { it.groupValues[1] }.toSet(), mapa.keys)
        assertEquals("5", mapa["localidade"])
        assertEquals(listOf("5", "7"), mapa["localidades"])
        assertEquals(-2, mapa["vendedor"])
        assertEquals(-2, mapa["vendedorDisable"])
        assertEquals(Int.MAX_VALUE, CarregamentoService.parametrosFaturas("a", "b", 2, "%", 9)["vendedorDisable"])
    }

    @Test
    fun `uma consulta odbc para varias localidades, saldo e nome como antes`() {
        val odbc = mock(OdbcClient::class.java)
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            linha(0, "50", "10", 11), linha(0, "50", "5", 12), linha(1, "20", "20", 13))))
        val servico = CarregamentoService(mock(BatchService::class.java), mock(OrdersService::class.java), mock(SqlQueriesService::class.java),
            odbc, mock(TaxNfeService::class.java), mock(SapEnvrioment::class.java), mock(RestTemplate::class.java),
            mock(AuthService::class.java), CarregamentoUtilizacoes(listOf(9)))

        val faturas = servico.searchFaturasReserva("2026-01-01", "2026-12-31", 2, "5,7", null)

        val params = argumentCaptor<Map<String, Any?>>()
        verify(odbc, times(2)).consultar(any(), params.capture(), any()) // busca + frete
        assertEquals(listOf("5", "7"), params.firstValue["localidades"])
        assertEquals(1, faturas.size) // linha 1 sem saldo some
        assertEquals(35.0, faturas[0].SaldoFatura!!.toDouble())
        assertEquals("PORTO VELHO - RO", faturas[0].Name)
    }

    @Test
    fun `pedidos e faturas trazem o nome da utilizacao pelo OUSG e ele chega no json`() {
        listOf("odbc/carregamento-pedidos.sql" to "d", "odbc/carregamento-faturas.sql" to "i").forEach { (arquivo, alias) ->
            val texto = SqlResource.carregar(arquivo)
            assertTrue(texto.contains("""LEFT JOIN "OUSG" u ON u."ID" = $alias."Usage""""), arquivo)
            assertTrue(texto.contains("""u."Usage" AS "UsageName""""), arquivo)
        }
        val pedido = OData(linkedMapOf<String, Any?>("CardCode" to "CLI1", "DocEntry" to 1, "Usage" to 9, "UsageName" to "Venda")).tryGetValue<OrderSales>()
        assertEquals("Venda", pedido.UsageName)
        assertEquals("Venda", br.andrew.sap.infrastructure.json.JacksonMappers.plain().readTree(br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().writeValueAsString(pedido))["UsageName"].asText())
    }

    private fun servicoCom(odbc: OdbcClient) = CarregamentoService(mock(BatchService::class.java), mock(OrdersService::class.java), mock(SqlQueriesService::class.java),
        odbc, mock(TaxNfeService::class.java), mock(SapEnvrioment::class.java), mock(RestTemplate::class.java),
        mock(AuthService::class.java), CarregamentoUtilizacoes(listOf(9)))

    private fun linhaComUsage(usage: Int?) = OData(linkedMapOf<String, Any?>("CardCode" to "CLI1", "DocEntry" to 1, "Usage" to usage)).tryGetValue<OrderSales>()

    @Test
    fun `UsageName vem do odbc pelo codigo da utilizacao`() {
        val odbc = mock(OdbcClient::class.java)
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            mapOf("ID" to 9, "Usage" to "Venda"), mapOf("ID" to "10.0", "Usage" to "Bonificacao"))))
        val linhas = listOf(linhaComUsage(9), linhaComUsage(10), linhaComUsage(99), linhaComUsage(null))

        servicoCom(odbc).preencherUsageName(linhas)

        assertEquals(listOf("Venda", "Bonificacao", null, null), linhas.map { it.UsageName })
    }

    @Test
    fun `falha do odbc nao derruba a lista e deixa UsageName vazio`() {
        val odbc = mock(OdbcClient::class.java)
        whenever(odbc.consultar(any(), any(), any())).thenThrow(RuntimeException("sap-odbc fora"))
        val linhas = listOf(linhaComUsage(9))

        assertEquals(linhas, servicoCom(odbc).preencherUsageName(linhas))
        assertEquals(null, linhas[0].UsageName)
    }

    @Test
    fun `sem utilizacao nas linhas nao chama o odbc`() {
        val odbc = mock(OdbcClient::class.java)
        servicoCom(odbc).preencherUsageName(listOf(linhaComUsage(null)))
        org.mockito.Mockito.verifyNoInteractions(odbc)
    }
}
