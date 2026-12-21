package br.andrew.sap.services.comercial

import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import java.nio.file.Files
import java.nio.file.Path

class EstornoNotaCanceladaVendaFuturaServiceTest {
    private fun linha(nota: Int, transId: Int) =
        mapOf<String, Any?>("DocEntry" to nota, "DocNum" to nota + 1000, "Contrato" to 7, "TransId" to transId, "Valor" to "10.5")

    @Test
    fun `estorna cada VFET pendente e segue quando um falha`() {
        val odbc = mock<OdbcClient> {
            on { consultar(any(), eq(mapOf("filiais" to listOf(4, 11))), any()) } doReturn
                QueryResponse(rows = listOf(linha(1, 100), linha(2, 200), linha(3, 300)))
        }
        val journals = mock<JournalEntriesService> { on { cancel("200") } doThrow RuntimeException("periodo fechado") }

        val estornados = EstornoNotaCanceladaVendaFuturaService(journals, odbc).estornarPendentes(listOf(4, 11))

        assertEquals(listOf(100, 300), estornados.map { it.transId })
        listOf("100", "200", "300").forEach { verify(journals).cancel(it) }
    }

    @Test
    fun `consulta so pega VFET ativo sem reconciliacao de NF cancelada de entrega`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/reclassificacao-nota-cancelada.sql"))
        assertTrue(sql.contains("nota.\"CANCELED\" = 'Y'"))
        assertTrue(sql.contains("nota.\"U_entrega_vf\" = '1'"))
        assertTrue(sql.contains("lancamento.\"TransCode\" = 'VFET'"))
        assertTrue(sql.contains("lancamento.\"StornoToTr\" IS NULL"))
        assertTrue(sql.contains("estorno.\"StornoToTr\" = lancamento.\"TransId\""))
        assertTrue(sql.contains("reconciliacao.\"Canceled\" = 'N'"))
        assertTrue(sql.contains("IN (:filiais)"))
    }
}
