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
    private val devolvidoPorNota = mock<br.andrew.sap.services.comercial.devolucao.DevolvidoPorNotaService>()
    private val service = DisponibilidadeDevolucaoEntrega(invoices, odbc, devolvidoPorNota)

    /** Quanto o saldo do contrato conta como devolvido da nota 10. */
    private fun devolvidoNoContrato(faturado: String, devolvido: String) {
        whenever(devolvidoPorNota.consultar(30)).thenReturn(mapOf(10 to br.andrew.sap.services.comercial.devolucao.DevolvidoDaNota(
            listOf(br.andrew.sap.services.comercial.devolucao.ItemDevolvidoDaNota("A", BigDecimal(faturado), BigDecimal(devolvido))))))
    }

    init { devolvidoNoContrato("5", "0") }
    private val admin = User("1", "Ana", UserOriginEnum.SalePerson, "ana", "", "", listOf(), listOf("admin"))

    private val linha = mapOf("LineNum" to 0, "ItemCode" to "A", "Dscription" to "Item", "unitMsr" to "UN", "Quantity" to "5", "InvQty" to "5", "LineTotal" to "50", "BaseType" to 17, "WhsCode" to "W", "ManBtchNum" to "Y", "ManSerNum" to "N", "BinActivat" to "N")
    private val movimento = mapOf("BaseLinNum" to 0, "ItemCode" to "A", "WhsCode" to "W", "BatchNum" to "X", "Quantity" to "5", "Direction" to 1)
    private fun retorno(doc: Int, qty: String) = mapOf("DocEntry" to doc, "LineNum" to 0, "BaseLine" to 0, "ItemCode" to "A", "WhsCode" to "W", "Quantity" to qty, "InvQty" to qty, "BatchNum" to "X", "BatchQty" to qty, "Direction" to 0, "BatchItem" to "A", "BatchWhs" to "W")

    private fun nota(filial: String = "2") {
        val invoice = Invoice("C1", null, listOf(Product("A", "5", "10").apply { LineNum = 0 }), filial).also {
            it.docEntry = 10; it.docNum = "20"; it.U_venda_futura = 30; it.U_entrega_vf = 1
        }
        whenever(invoices.getById(10)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(invoice))))
    }

    /** Answers each availability SQL by a fragment unique to its resource file. */
    private fun sap(
        identidades: Int = 1, indiretas: List<Map<String, Any?>> = emptyList(), indiretasFalham: Boolean = false,
        valores: Map<String, Any?> = mapOf("DocTotal" to "50", "TotalExpns" to "0", "DiscSum" to "0", "SumDec" to 2, "TotalLinhas" to "50"),
        fretes: List<Map<String, Any?>> = emptyList(), linhasTruncadas: Boolean = false,
        retornos: List<Map<String, Any?>> = listOf(retorno(1, "1"), retorno(2, "2")),
        deducoes: List<Map<String, Any?>> = emptyList(), precos: Map<String, Any?> = emptyMap(),
    ) {
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { chamada ->
            val sql = chamada.getArgument<String>(0)
            when {
                "JOIN ORDN" in sql -> if (indiretasFalham) throw IllegalStateException("odbc") else QueryResponse(rows = indiretas)
                "OBTN" in sql -> QueryResponse(rows = listOf(mapOf("ItemCode" to "A", "BatchNum" to "X", "Identidades" to identidades)))
                "CROSS JOIN OADM" in sql -> QueryResponse(rows = listOf(valores))
                "FROM INV4 T" in sql -> QueryResponse(rows = deducoes)
                "FROM INV13" in sql -> QueryResponse(rows = fretes)
                "FROM RIN1 R" in sql -> QueryResponse(rows = retornos)
                "FROM IBT1 B" in sql -> QueryResponse(rows = listOf(movimento))
                "FROM INV1 I" in sql -> QueryResponse(rows = listOf(linha + precos), truncated = linhasTruncadas)
                else -> error("unexpected SQL: $sql")
            }
        }
    }

    @Test fun `quantity precision comes with the invoice amounts and fails closed`() {
        sap(valores = mapOf("QtyDec" to 4, "SumDec" to 2))
        assertEquals(4, service.casasQuantidade(10))
        listOf(mapOf("QtyDec" to 11), mapOf("SumDec" to 2)).forEach { linha ->
            sap(valores = linha)
            org.junit.jupiter.api.assertThrows<IllegalArgumentException> { service.casasQuantidade(10) }
        }
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = emptyList()))
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { service.casasQuantidade(10) }
    }

    @Test fun `return without base document reconciled with the invoice reduces what is left`() {
        nota(); sap(retornos = emptyList()); devolvidoNoContrato("5", "5")
        val total = service.consultar(30, 10, admin)
        assertEquals(0, BigDecimal("5").compareTo(total.linhas.single().devolvido))
        assertEquals(0, total.linhas.single().disponivel.signum())
        val pedido = { quantidade: String -> PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0, "A", BigDecimal(quantidade),
            listOf(LotePedidoDevolucao("X", BigDecimal(quantidade)))))) }
        assertEquals("Quantidade maior que a disponível",
            org.junit.jupiter.api.assertThrows<IllegalArgumentException> { SelecaoDevolucaoEntrega().validar(total, pedido("1"), 3) }.message)

        // 3 copied from the invoice and 1 without base document: 1 left; the copied ones are not counted twice
        sap(); devolvidoNoContrato("5", "4")
        val parcial = service.consultar(30, 10, admin)
        assertEquals(0, BigDecimal.ONE.compareTo(parcial.linhas.single().disponivel))
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { SelecaoDevolucaoEntrega().validar(parcial, pedido("2"), 3) }
        SelecaoDevolucaoEntrega().validar(parcial, pedido("1"), 3)
    }

    @Test fun `returned quantity that cannot be read stops the return`() {
        nota(); sap()
        whenever(devolvidoPorNota.consultar(30)).thenReturn(emptyMap())
        assertTrue(service.consultar(30, 10, admin).bloqueios.any { it.codigo == "DEVOLVIDO_NAO_VERIFICADO" })
        whenever(devolvidoPorNota.consultar(30)).thenThrow(IllegalStateException("odbc"))
        assertEquals("odbc", org.junit.jupiter.api.assertThrows<IllegalStateException> { service.consultar(30, 10, admin) }.message)
    }

    @Test fun `aggregates repeated returns independently and does not block without evidence`() {
        nota(); sap()
        val result = service.consultar(30, 10, admin)
        assertEquals(0, BigDecimal("2").compareTo(result.linhas.single().disponivel))
        assertEquals(0, BigDecimal("2").compareTo(result.linhas.single().lotes.single().disponivel))
        assertEquals(emptyList<Bloqueio>(), result.bloqueios)
        assertNotNull(result.valores)
    }

    private fun codigosComRetorno(filial: String, deposito: String, depositoLote: String): Set<String> {
        nota(filial); sap(retornos = listOf(retorno(1, "1") + mapOf("WhsCode" to deposito, "BatchWhs" to depositoLote)))
        val result = service.consultar(30, 10, admin)
        if (result.bloqueios.isEmpty()) assertEquals(0, BigDecimal("4").compareTo(result.linhas.single().lotes.single().disponivel))
        return result.bloqueios.map { it.codigo }.toSet()
    }

    @Test fun `branch 2 return in the return warehouse does not block the next one`() {
        assertEquals(emptySet<String>(), codigosComRetorno("2", "500.05", "500.05"))
        assertEquals(emptySet<String>(), codigosComRetorno("2", "W", "W"))
    }

    @Test fun `return warehouse is accepted only on branch 2 and must match its batches`() {
        listOf("4", "11").forEach { assertTrue("RETORNO_DIVERGENTE" in codigosComRetorno(it, "500.05", "500.05"), it) }
        assertTrue("RETORNO_DIVERGENTE" in codigosComRetorno("2", "500.06", "500.06"))
        assertTrue("LOTE_RETORNO_DIVERGENTE" in codigosComRetorno("2", "500.05", "W"))
        assertTrue("LOTE_RETORNO_DIVERGENTE" in codigosComRetorno("2", "W", "500.05"))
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

    private fun deducao(parte: String, valor: String, taxa: String) = mapOf("LineNum" to 0, "Parte" to parte, "Deducao" to valor, "Taxa" to taxa)

    @Test fun `price and deductions are kept only when they reproduce the invoice`() {
        val valores = mapOf("DocTotal" to "48.60", "TotalExpns" to "10", "DiscSum" to "0", "SumDec" to 2, "TotalLinhas" to "50")
        val fretes = listOf(mapOf("LineNum" to 0, "Frete" to "10"))
        nota(); sap(valores = valores, fretes = fretes, precos = mapOf("PriceBefDi" to "12.5", "DiscPrcnt" to "20"),
            deducoes = listOf(deducao("MERCADORIA", "9.50", "19"), deducao("FRETE", "1.90", "19")))
        val exata = service.consultar(30, 10, admin).valores!!.linhas.single()
        assertEquals(0, BigDecimal("10").compareTo(exata.preco))
        assertEquals(0, BigDecimal("0.19").compareTo(exata.deducao)); assertEquals(0, BigDecimal("0.19").compareTo(exata.deducaoFrete))
        assertEquals(0, exata.tributos.signum())

        // reduced base: the share the invoice shows, not the nominal rate
        sap(valores = valores, fretes = fretes, deducoes = listOf(deducao("MERCADORIA", "5.00", "12"), deducao("FRETE", "6.40", "64")))
        assertEquals(0, BigDecimal("0.1").compareTo(service.consultar(30, 10, admin).valores!!.linhas.single().deducao))

        // another tax in the total, or a price that does not give the line: back to the apportioned estimate
        sap(valores = valores, fretes = fretes, precos = mapOf("PriceBefDi" to "9.99", "DiscPrcnt" to "0"),
            deducoes = listOf(deducao("MERCADORIA", "9.50", "19")))
        val rateada = service.consultar(30, 10, admin).valores!!.linhas.single()
        assertNull(rateada.preco); assertNull(rateada.deducao); assertNull(rateada.deducaoFrete)
        assertEquals(BigDecimal("-11.40"), rateada.tributos)
    }
}
