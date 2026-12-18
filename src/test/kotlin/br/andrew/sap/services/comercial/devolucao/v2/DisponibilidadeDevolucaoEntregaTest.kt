package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.kotlin.*
import java.math.BigDecimal

class DisponibilidadeDevolucaoEntregaTest {
    private val invoices = mock<InvoiceService>()
    private val odbc = mock<OdbcClient>()
    private val service = DisponibilidadeDevolucaoEntrega(invoices, odbc)
    private val admin = User("1", "Ana", UserOriginEnum.SalePerson, "ana", "", "", listOf(), listOf("admin"))

    @Test fun `aggregates repeated returns independently and blocks unproven provenance`() {
        val invoice = Invoice("C1", null, listOf(), "2").also {
            it.docEntry = 10; it.docNum = "20"; it.U_venda_futura = 30; it.U_entrega_vf = 1
        }
        whenever(invoices.getById(10)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(invoice))))
        val linha = mapOf("LineNum" to 0, "ItemCode" to "A", "Dscription" to "Item", "unitMsr" to "UN", "Quantity" to "5", "InvQty" to "5", "LineTotal" to "50", "BaseType" to 17, "WhsCode" to "W", "ManBtchNum" to "Y", "ManSerNum" to "N", "BinActivat" to "N")
        val movimento = mapOf("BaseLinNum" to 0, "ItemCode" to "A", "WhsCode" to "W", "BatchNum" to "X", "Quantity" to "5", "Direction" to 1)
        fun retorno(doc: Int, qty: String) = mapOf("DocEntry" to doc, "LineNum" to 0, "BaseLine" to 0, "ItemCode" to "A", "WhsCode" to "W", "Quantity" to qty, "InvQty" to qty, "BatchNum" to "X", "BatchQty" to qty, "Direction" to 0, "BatchItem" to "A", "BatchWhs" to "W")
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(linha)), QueryResponse(rows = listOf(movimento)), QueryResponse(rows = listOf(retorno(1, "1"), retorno(2, "2"))))
        val result = service.consultar(30, 10, admin)
        assertEquals(0, BigDecimal("2").compareTo(result.linhas.single().disponivel))
        assertEquals(0, BigDecimal("2").compareTo(result.linhas.single().lotes.single().disponivel))
        assertTrue(result.bloqueios.any { it.codigo == "DEVOLUCAO_INDIRETA_NAO_VERIFICADA" })
        assertTrue(result.bloqueios.any { it.codigo == "IDENTIDADE_LOTE_NAO_VERIFICADA" })
    }

    @Test fun `rejects wrong contract or branch before reading balances`() {
        val invoice = Invoice("C1", null, listOf(), "2").also {
            it.docEntry = 10; it.U_venda_futura = 30; it.U_entrega_vf = 1
        }
        whenever(invoices.getById(10)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(invoice))))
        val otherBranch = User("2", "Bia", UserOriginEnum.SalePerson, "bia", "", "", listOf(4), listOf("vf_devolucao_entrega"))
        assertThrows(IllegalArgumentException::class.java) { service.consultar(31, 10, admin) }
        assertThrows(IllegalArgumentException::class.java) { service.consultar(30, 10, otherBranch) }
        verifyNoInteractions(odbc)
    }
}
