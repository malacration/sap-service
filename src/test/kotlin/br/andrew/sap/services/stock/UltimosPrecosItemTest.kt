package br.andrew.sap.services.stock

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import java.math.BigDecimal

/** O Service Layer nao publica consulta com OUGP: os precos do item vem do gateway. */
class UltimosPrecosItemTest {
    @Test
    fun `precos do gateway chegam na calculadora, e o custo que falta no cadastro fica zero`() {
        val odbc = mock<OdbcClient> {
            on { consultar(argThat { contains("OUGP") }, eq(mapOf("item" to "PAC1", "deposito" to "502.06")), any()) } doReturn QueryResponse(rows = listOf(mapOf(
                "ItemCode" to "PAC1", "LastPurPrc" to "51.4409", "LstEvlPric" to "51.8425", "AvgPrice" to "0", "U_productionCost" to null,
                "InvntryUom" to "SACA 30KG", "UgpCode" to "SACA", "UgpName" to "SACA 30KG")))
        }
        val sql = mock<SqlQueriesService> { on { execute(eq("item-ultima-nf-entrada.sql"), any<br.andrew.sap.infrastructure.odata.Parameter>()) } doReturn OData(linkedMapOf("value" to "[]")) }
        val preco = ItemsService(mock(), mock(), mock(), sql, mock(), odbc).getLastPrice("PAC1", "502.06").single()
        assertEquals(listOf(BigDecimal("51.4409"), BigDecimal.ZERO, "SACA 30KG"), listOf(preco.LastPurPrc, preco.U_productionCost, preco.UgpName))
    }
}
