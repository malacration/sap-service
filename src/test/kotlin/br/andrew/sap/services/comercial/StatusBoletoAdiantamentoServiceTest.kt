package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.OdbcException
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class StatusBoletoAdiantamentoServiceTest {
    private val odbc = mock<OdbcClient>()
    private val service = StatusBoletoAdiantamentoService(odbc)

    @Test
    fun `retorna todas as situacoes incluindo status desconhecido`() {
        whenever(odbc.consultar(any(), eq(mapOf("docEntry" to 123)), eq(1000))).thenReturn(
            QueryResponse(rows = listOf(mapOf("NossoNumero" to "12", "Status" to "Cancelado"), mapOf("Status" to null))))
        assertEquals(listOf(StatusBoletoAdiantamento("12", "Cancelado"), StatusBoletoAdiantamento(null, null)), service.consultar(123))
    }

    @Test
    fun `indisponibilidade nao e tratada como lista vazia`() {
        whenever(odbc.consultar(any(), eq(mapOf("docEntry" to 123)), eq(1000))).thenThrow(OdbcException("erro", "Falha"))
        assertThrows<OdbcException> { service.consultar(123) }
    }
}
