package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock

class BoletoBancoContratoServiceTest {
    private fun linha(id: Int, status: String, desfeito: String) = mapOf<String, Any?>(
        "Id" to id, "Adiantamento" to 14428, "AdiantamentoNum" to 6249, "Parcela" to 1, "NossoNumero" to "351",
        "Vencimento" to "2027-01-26T00:00", "Valor" to "24044", "Status" to status, "Situacao" to "Baixado",
        "Ocorrencia" to null, "AdiantamentoDesfeito" to desfeito)

    @Test
    fun `alerta so quando o adiantamento foi desfeito e o boleto nao foi cancelado no banco`() {
        val odbc = mock<OdbcClient> {
            on { consultar(any(), eq(mapOf("contrato" to 658)), any()) } doReturn QueryResponse(rows = listOf(
                linha(1, "Cancelado", "S"), linha(2, "Confirmado", "S"), linha(3, "Confirmado", "N")))
        }
        val boletos = BoletoBancoContratoService(odbc).listar(658)
        assertEquals(listOf(false, true, false), boletos.map { it.alerta })
        assertEquals("2027-01-26", boletos.first().vencimento)
        assertEquals(6249, boletos.first().adiantamentoNum)
    }
}
