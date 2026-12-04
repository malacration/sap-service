package br.andrew.sap.services.logistica

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.logistica.Carregamento
import br.andrew.sap.model.logistica.CarregamentoLinha
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.fiscal.TaxNfeService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.security.AuthService
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.web.client.RestTemplate

/**
 * Caminho "ordem com notas ja emitidas e so retirada pendente": a tela manda lote de TODAS as linhas da ordem
 * (inclusive as ja faturadas/entregues), mas so as entregas do que falta sao montadas, entao so as linhas
 * pendentes pedem lote.
 */
class CarregamentoEntregasFaltantesTest {

    private val odbc = mock(OdbcClient::class.java)
    private val sql = mock(SqlQueriesService::class.java)
    private val servico = CarregamentoService(mock(BatchService::class.java), mock(OrdersService::class.java), sql, odbc,
        mock(TaxNfeService::class.java), mock(SapEnvrioment::class.java), mock(RestTemplate::class.java),
        mock(AuthService::class.java), CarregamentoUtilizacoes(listOf(9)))

    private fun linhaDaFatura(linha: Int, item: String) = mapOf(
        "CardCode" to "C1", "BPLId" to 2, "SlpCode" to 7, "ChaveAcesso" to "CHAVE", "LineNum" to linha, "ItemCode" to item,
        "Quantity" to 10, "OpenQty" to 10, "LineTotal" to 100, "CFOPCode" to "6922", "WhsCode" to "500.01", "Desonerado" to 0)

    @Test
    fun `entrega faltante pede lote so da linha pendente e ignora as ja cobertas`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(
            QueryResponse(rows = listOf(linhaDaFatura(0, "PAC0"), linhaDaFatura(1, "PAC1"))))
        whenever(sql.execute(any<String>(), any<List<Parameter>>())).thenReturn(
            ObjectMapper().registerModule(KotlinModule.Builder().build()).readValue<OData>("""{"value":[{"SeqCode":88}]}"""))

        val retiradas = listOf(
            CarregamentoLinha(U_docEntryFatura = 60, U_baseLine = 0, U_qtdRetirada = 10.0, U_itemCode = "PAC0"),
            CarregamentoLinha(U_docEntryFatura = 60, U_baseLine = 1, U_qtdRetirada = 6.0, U_itemCode = "PAC1"),
        )
        // A linha 0 ja foi entregue por inteiro; a 1 recebeu 2 de 6.
        val faltantes = CarregamentoService.retiradasFaltantes(retiradas,
            listOf(EntregaRetirada(900, 60, 0, 10.0), EntregaRetirada(901, 60, 1, 2.0)))
        assertEquals(listOf(1), faltantes.map { it.U_baseLine })

        val pediramLote = mutableListOf<Pair<Int, Int?>>()
        val entregas = servico.entregasDaOrdem(Carregamento(5, null, "Aberto", U_filial = null, U_placa = null, U_motorista = null,
            U_capacidadeCaminhao = null, U_transportadora = null), faltantes) { fatura, produto ->
            pediramLote += fatura to produto.BaseLine
            emptyList()
        }

        assertEquals(listOf(60 to 1), pediramLote)
        assertEquals(1, entregas.size)
        assertEquals(1, entregas.first().first.DocumentLines.size)
        assertEquals("4", entregas.first().first.DocumentLines.first().Quantity.toString().removeSuffix(".0"))
    }
}
