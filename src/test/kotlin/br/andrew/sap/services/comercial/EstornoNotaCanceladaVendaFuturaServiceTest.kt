package br.andrew.sap.services.comercial

import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.nio.file.Files
import java.nio.file.Path

class EstornoNotaCanceladaVendaFuturaServiceTest {
    private val trava = travaLocal()

    @Test
    fun `contrato em uso fica para a proxima, e o que mudou depois da consulta nao e estornado`() {
        val journals = mock<JournalEntriesService>()
        val odbc = mock<OdbcClient> { on { consultar(any(), any(), any()) }.thenReturn(QueryResponse(rows = listOf(linha(1, 100))),
            QueryResponse(rows = listOf(linha(1, 100))), QueryResponse(rows = listOf())) }
        val servico = EstornoNotaCanceladaVendaFuturaService(journals, odbc, trava, "2026-12-01")
        trava.executar(7) { assertEquals(0, servico.estornarPendentes(listOf(4)) { false }.size) }
        assertEquals(0, servico.estornarPendentes(listOf(4)) { false }.size)
        verify(journals, never()).cancel(any())
    }

    private fun linha(nota: Int, transId: Int) =
        mapOf<String, Any?>("DocEntry" to nota, "DocNum" to nota + 1000, "Contrato" to 7, "TransId" to transId, "Valor" to "10.5", "Data" to "2026-12-01")

    @Test
    fun `estorna cada VFET pendente e segue quando um falha`() {
        val odbc = mock<OdbcClient> {
            on { consultar(any(), eq(mapOf("filiais" to listOf(4, 11))), any()) } doReturn
                QueryResponse(rows = listOf(linha(1, 100), linha(2, 200), linha(3, 300)))
        }
        val journals = mock<JournalEntriesService> { on { cancel("200") } doThrow RuntimeException("periodo fechado") }

        val estornados = EstornoNotaCanceladaVendaFuturaService(journals, odbc, trava, "2026-12-01").estornarPendentes(listOf(4, 11)) { false }

        assertEquals(listOf(100, 300), estornados.map { it.transId })
        listOf("100", "200", "300").forEach { verify(journals).cancel(it) }
    }

    @Test
    fun `contrato da lista de correcao nao e estornado e falha ao le-la interrompe tudo`() {
        val odbc = mock<OdbcClient> { on { consultar(any(), any(), any()) } doReturn
            QueryResponse(rows = listOf(linha(1, 100), linha(2, 200) + ("Contrato" to 8))) }
        val journals = mock<JournalEntriesService>()
        val servico = EstornoNotaCanceladaVendaFuturaService(journals, odbc, trava, "2026-12-01")

        assertEquals(listOf(200), servico.estornarPendentes(listOf(4)) { it == 7 }.map { it.transId })
        verify(journals, never()).cancel("100")
        assertThrows<IllegalStateException> { servico.estornarPendentes(listOf(4)) { error("lista ilegivel") } }
        verify(journals, times(1)).cancel(any())
    }

    @Test
    fun `sem data, com data invalida ou antes dela nada e estornado`() {
        val antigo = linha(1, 100) + ("Data" to "2026-11-30")
        val odbc = mock<OdbcClient> { on { consultar(any(), any(), any()) } doReturn QueryResponse(rows = listOf(antigo, linha(2, 200))) }
        val journals = mock<JournalEntriesService>()
        listOf("", "01/12/2026").forEach { data ->
            assertEquals(listOf<Int>(), EstornoNotaCanceladaVendaFuturaService(journals, odbc, trava, data).estornarPendentes(listOf(4)) { false }.map { it.transId }, data)
        }
        assertEquals(listOf<Int>(), EstornoNotaCanceladaVendaFuturaService(journals, odbc, trava).estornarPendentes(listOf(4)) { false }.map { it.transId }, "padrao")
        verify(journals, never()).cancel(any())

        assertEquals(listOf(200), EstornoNotaCanceladaVendaFuturaService(journals, odbc, trava, "2026-12-01").estornarPendentes(listOf(4)) { false }.map { it.transId })
        verify(journals, never()).cancel("100")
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
