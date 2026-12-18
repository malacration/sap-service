package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.model.sistema.SapEnvrioment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.LocalDate

class VencimentosOriginaisServiceTest {
    private val odbc = mock<OdbcClient>()
    private val env = SapEnvrioment("https://sap", "user", "password", "SBOPIX")
    private val service = VencimentosOriginaisService(odbc, env)

    @Test
    fun `data e null explicito sao lidos do HANA`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(
            QueryResponse(rows = listOf(mapOf("currentSchema" to "sbopix", "docEntry" to 2, "cardCode" to "C1", "docTotal" to "100", "docDueDate" to "2027-01-15", "bplId" to 2, "original" to "2026-12-06T00:00:00"))),
            QueryResponse(rows = listOf(mapOf("currentSchema" to "SBOPIX", "docEntry" to 3, "cardCode" to "C1", "docTotal" to "100", "docDueDate" to "2027-01-15", "bplId" to 2, "original" to null))))
        val values = service.consultar(listOf(2, 3))
        assertEquals(LocalDate.of(2026, 12, 6), values[2]?.original)
        assertEquals(null, values[3]?.original)
    }

    @Test
    fun `schema de conexao divergente recusa antes de confiar nos dados`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            mapOf("currentSchema" to "SBOPIX_HMG", "docEntry" to 2, "cardCode" to "C1", "docTotal" to "100",
                "docDueDate" to "2027-01-15", "bplId" to 2, "original" to null))))
        val error = assertThrows<IllegalStateException> { service.consultar(listOf(2)) }
        assertTrue(error.message!!.contains("difere do CompanyDB"), error.message)
    }

    @Test
    fun `consulta de identidade ausente ou com falha recusa`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            mapOf("docEntry" to 2, "cardCode" to "C1", "docTotal" to "100", "docDueDate" to "2027-01-15", "original" to null))))
        assertThrows<IllegalStateException> { service.consultar(listOf(2)) }

        whenever(odbc.consultar(any(), any(), any())).thenThrow(IllegalStateException("offline"))
        assertThrows<IllegalStateException> { service.consultar(listOf(2)) }
    }

    @Test
    fun `sql qualifica ODPI com CompanyDB configurado e obtem schema na mesma consulta`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            mapOf("currentSchema" to "SBOPIX", "docEntry" to 2, "cardCode" to "C1", "docTotal" to "100",
                "docDueDate" to "2027-01-15", "original" to null))))
        service.consultar(listOf(2))
        val sql = org.mockito.kotlin.argumentCaptor<String>()
        org.mockito.kotlin.verify(odbc).consultar(sql.capture(), any(), any())
        assertTrue(sql.firstValue.contains("CURRENT_SCHEMA"), sql.firstValue)
        assertTrue(sql.firstValue.contains("FROM \"SBOPIX\".\"ODPI\""), sql.firstValue)
    }

    @Test
    fun `ausencia de linha ou coluna recusa consulta`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = emptyList()),
            QueryResponse(rows = listOf(emptyMap())))
        assertThrows<IllegalStateException> { service.consultar(listOf(2)) }
        assertThrows<IllegalStateException> { service.consultar(listOf(2)) }
    }
}
