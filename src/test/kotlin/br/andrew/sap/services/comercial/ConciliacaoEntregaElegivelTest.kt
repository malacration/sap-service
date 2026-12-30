package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertTrue

class ConciliacaoEntregaElegivelTest {
    private val invoice = Invoice("C1", null, listOf(Product("P1", "1", "1")), "1").also { it.docEntry = 123 }

    private fun service(rows: List<Map<String, Any?>>): ApropriacaoVendaFuturaService {
        val odbc = mock<OdbcClient> {
            on { consultar(any(), eq(mapOf("nota" to 123)), eq(1)) } doReturn QueryResponse(rows = rows)
        }
        return ApropriacaoVendaFuturaService(mock<InvoiceService>(), mock<JournalEntriesService>(),
            mock<InternalReconciliationsService>(), mock<BatchService>(), odbc, "item", 1, 9, "conta")
    }

    @Test
    fun `only a positively eligible invoice may proceed`() {
        service(listOf(mapOf("Elegivel" to 1))).verificarEntregaAutomatica(invoice)
        assertThrows<Exception> { service(emptyList()).verificarEntregaAutomatica(invoice) }
        assertThrows<Exception> { service(listOf(mapOf("Elegivel" to null))).verificarEntregaAutomatica(invoice) }
    }

    @Test
    fun `query excludes cancelled reversed and returned invoices`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/entrega-elegivel-conciliacao.sql"))
        assertTrue(sql.contains("nota.\"CANCELED\" = 'N'"))
        assertTrue(sql.contains("COALESCE(nota.\"U_vf_estornada\", '0') <> '1'"))
        assertTrue(sql.contains("linha.\"BaseType\" = 13"))
        assertTrue(sql.contains("linha.\"BaseEntry\" = nota.\"DocEntry\""))
        assertTrue(sql.contains("devolucao.\"CANCELED\" = 'N'"))
    }
}
