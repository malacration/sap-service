package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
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

    private val linha = mapOf("LineNum" to 0, "ItemCode" to "A", "Dscription" to "Item", "unitMsr" to "UN", "Quantity" to "5", "InvQty" to "5", "LineTotal" to "50", "BaseType" to 17, "WhsCode" to "W", "ManBtchNum" to "Y", "ManSerNum" to "N", "BinActivat" to "N")
    private val movimento = mapOf("BaseLinNum" to 0, "ItemCode" to "A", "WhsCode" to "W", "BatchNum" to "X", "Quantity" to "5", "Direction" to 1)
    private fun retorno(doc: Int, qty: String) = mapOf("DocEntry" to doc, "LineNum" to 0, "BaseLine" to 0, "ItemCode" to "A", "WhsCode" to "W", "Quantity" to qty, "InvQty" to qty, "BatchNum" to "X", "BatchQty" to qty, "Direction" to 0, "BatchItem" to "A", "BatchWhs" to "W")

    private fun nota() {
        val invoice = Invoice("C1", null, listOf(Product("A", "5", "10").apply { LineNum = 0 }), "2").also {
            it.docEntry = 10; it.docNum = "20"; it.U_venda_futura = 30; it.U_entrega_vf = 1
        }
        whenever(invoices.getById(10)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(invoice))))
    }

    /** Answers each availability SQL by a fragment unique to its resource file. */
    private fun sap(
        identidades: Int = 1, indiretas: List<Map<String, Any?>> = emptyList(), indiretasFalham: Boolean = false,
        valores: Map<String, Any?> = mapOf("DocTotal" to "50", "TotalExpns" to "0", "DiscSum" to "0", "SumDec" to 2, "TotalLinhas" to "50"),
        fretes: List<Map<String, Any?>> = emptyList(), linhasTruncadas: Boolean = false,
    ) {
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { chamada ->
            val sql = chamada.getArgument<String>(0)
            when {
                "JOIN ORDN" in sql -> if (indiretasFalham) throw IllegalStateException("odbc") else QueryResponse(rows = indiretas)
                "OBTN" in sql -> QueryResponse(rows = listOf(mapOf("ItemCode" to "A", "BatchNum" to "X", "Identidades" to identidades)))
                "CROSS JOIN OADM" in sql -> QueryResponse(rows = listOf(valores))
                "FROM INV13" in sql -> QueryResponse(rows = fretes)
                "FROM RIN1 R" in sql -> QueryResponse(rows = listOf(retorno(1, "1"), retorno(2, "2")))
                "FROM IBT1 B" in sql -> QueryResponse(rows = listOf(movimento))
                "FROM INV1 I" in sql -> QueryResponse(rows = listOf(linha), truncated = linhasTruncadas)
                else -> error("unexpected SQL: $sql")
            }
        }
    }

    @Test fun `aggregates repeated returns independently and does not block without evidence`() {
        nota(); sap()
        val result = service.consultar(30, 10, admin)
        assertEquals(0, BigDecimal("2").compareTo(result.linhas.single().disponivel))
        assertEquals(0, BigDecimal("2").compareTo(result.linhas.single().lotes.single().disponivel))
        assertEquals(emptyList<Bloqueio>(), result.bloqueios)
        assertNotNull(result.valores)
    }

    @Test fun `an unlinked return of the customer blocks and names the documents`() {
        nota()
        sap(indiretas = listOf(
            mapOf("Tipo" to "ORIN", "DocEntry" to 143828, "DocNum" to 2800, "LineNum" to 0, "ItemCode" to "A", "BaseType" to -1, "BaseEntry" to null),
            mapOf("Tipo" to "ORDN", "DocEntry" to 7, "DocNum" to 15, "LineNum" to 1, "ItemCode" to "A", "BaseType" to -1, "BaseEntry" to null),
        ))
        val bloqueio = service.consultar(30, 10, admin).bloqueios.single { it.codigo == "DEVOLUCAO_INDIRETA_NAO_VERIFICADA" }
        assertTrue("nota de crédito nº 2800" in bloqueio.mensagem && "devolução nº 15" in bloqueio.mensagem, bloqueio.mensagem)
    }

    @Test fun `a failed indirect-return query blocks`() {
        nota(); sap(indiretasFalham = true)
        assertTrue(service.consultar(30, 10, admin).bloqueios.any { it.codigo == "DEVOLUCAO_INDIRETA_NAO_VERIFICADA" })
    }

    @Test fun `batch identity blocks only when it is missing or ambiguous`() {
        listOf(0, 2).forEach { total ->
            nota(); sap(identidades = total)
            val bloqueio = service.consultar(30, 10, admin).bloqueios.single { it.codigo == "IDENTIDADE_LOTE_NAO_VERIFICADA" }
            assertTrue("($total cadastros" in bloqueio.mensagem)
        }
    }

    @Test fun `a truncated query fails instead of producing a partial snapshot`() {
        nota(); sap(linhasTruncadas = true)
        assertThrows(IllegalStateException::class.java) { service.consultar(30, 10, admin) }
    }

    @Test fun `estimate inputs follow the invoice and missing inputs leave them out`() {
        nota()
        sap(valores = mapOf("DocTotal" to "2877.32", "TotalExpns" to "640", "DiscSum" to "0", "SumDec" to 2, "TotalLinhas" to "50"),
            fretes = listOf(mapOf("LineNum" to 0, "Frete" to "640")))
        val base = requireNotNull(service.consultar(30, 10, admin).valores)
        assertEquals(BigDecimal("2187.32"), base.ajusteTributos)
        assertEquals(ValorLinhaDevolucao(0, BigDecimal("50.00"), BigDecimal("640.00"), BigDecimal("2187.32")), base.linhas.single())
        nota(); sap(valores = mapOf("DocTotal" to "50", "TotalExpns" to "0", "DiscSum" to "0", "SumDec" to 2, "TotalLinhas" to "51"))
        val semBase = service.consultar(30, 10, admin)
        assertNull(semBase.valores)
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
