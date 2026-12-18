package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.LocalDate

class VencimentosOriginaisServiceTest {
    private val odbc = mock<OdbcClient>()
    private val service = VencimentosOriginaisService(odbc)

    @Test
    fun `data e null explicito sao lidos do HANA`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(
            QueryResponse(rows = listOf(mapOf("docEntry" to 2, "cardCode" to "C1", "docTotal" to "100", "docDueDate" to "2027-01-15", "bplId" to 2, "original" to "2026-12-06T00:00:00"))),
            QueryResponse(rows = listOf(mapOf("docEntry" to 3, "cardCode" to "C1", "docTotal" to "100", "docDueDate" to "2027-01-15", "bplId" to 2, "original" to null))))
        val values = service.consultar(listOf(2, 3))
        assertEquals(LocalDate.of(2026, 12, 6), values[2]?.original)
        assertEquals(null, values[3]?.original)
    }

    @Test
    fun `ausencia de linha ou coluna recusa consulta`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = emptyList()),
            QueryResponse(rows = listOf(emptyMap())))
        assertThrows<IllegalStateException> { service.consultar(listOf(2)) }
        assertThrows<IllegalStateException> { service.consultar(listOf(2)) }
    }
}
