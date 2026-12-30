package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.nio.file.Path

/** Entregas do contrato e a devolucao que conta. Os numeros sao de contratos reais (producao, 2026-12-22). */
class EntregasComSaqueDiretoTest {
    private val invoices = mock<InvoiceService>()
    private val creditNotes = mock<CreditNotesService>()
    private val impostos = mock<ImpostosDesonerados>().also { whenever(it.ids).thenReturn(listOf()) }
    private val odbc = mock<OdbcClient>()
    private val service = StatusContratoVendaFuturaService(mock(), invoices, creditNotes, impostos, odbc, "ADT")

    private fun documento(tipo: DocumentTypes, entry: Int, quantidade: Int, base: Int?, item: String) =
        Document("C1", "2027-01-16", listOf(Product(item, quantidade.toString(), "10").also {
            it.BaseType = if (base == null) -1 else DocumentTypes.oInvoices.value
            it.BaseEntry = base
        }), "2").also {
            it.docEntry = entry; it.docObjectCode = tipo; it.Cancelled = Cancelled.tNO; it.docDate = "2026-12-%02d".format(entry)
        }

    private fun nota(entry: Int, quantidade: Int, entrega: Int = 1, marcada: Boolean = false, item: String = "A") =
        documento(DocumentTypes.oInvoices, entry, quantidade, null, item).also {
            it.U_entrega_vf = entrega; it.U_vf_estornada = if (marcada) 1 else 0
        }

    private fun devolucao(entry: Int, quantidade: Int, base: Int?, item: String = "A") =
        documento(DocumentTypes.oCreditNotes, entry, quantidade, base, item)

    private fun sap(notas: List<Document> = listOf(), devolucoes: List<Document> = listOf(), devolucoesComSaque: List<Document> = listOf()) {
        whenever(invoices.getAll(eq(Document::class.java), any<Filter>())).thenAnswer { chamada ->
            assertTrue("U_entrega_vf eq '1'" in chamada.getArgument<Filter>(1).toString())
            notas.filter { it.U_entrega_vf == 1 }
        }
        whenever(creditNotes.getAll(eq(Document::class.java), any<Filter>()))
            .thenAnswer { if ("DownPaymentAmountSC gt 0" in it.getArgument<Filter>(1).toString()) devolucoesComSaque else devolucoes }
    }

    /** Notas que o SAP mostra conciliadas com uma devolucao sem documento base. */
    private fun conciliadas(contrato: Int, vararg notas: Int) = whenever(odbc.consultar(any(), eq(mapOf("contrato" to contrato)), any()))
        .thenReturn(QueryResponse(rows = notas.map { mapOf("Nota" to "$it") }))

    private fun contrato(quantidade: Double, status: Status = Status.entregue) =
        Contrato(1, "C1", mutableListOf(Item("A", "Produto", 10.0, quantidade, 10.0, 0.0, 0.0, "SC")), 7, "Cliente", 2)
            .also { it.U_status = status }

    class Doc(val tipo: String, val id: Int, val qtd: Int, val entrega: Int = 1, val marcada: Boolean = false, val saque: Int = 0,
              val base: Int? = null, val conciliada: Int? = null, val item: String = "A", val cancelada: Boolean = false)
    class Caso(val caso: String, val entregue: Int, val docs: List<Doc>)

    /**
     * A mesma tabela roda contra os SQLs em src/test/python/test_entregas_vf_sql.py. Fica fora a conta do SAP
     * (SBO_SP_VALIDACAO_VENDA_FUTURA, erro 7, no sap-sql): ela conta todas as notas e nao limita a devolucao em dobro.
     */
    @Test
    fun `tabela de casos da entrega liquida`() {
        val casos = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()
            .readValue(Files.readString(Path.of("src/test/resources/fixtures/entregas-vf-casos.json")), Array<Caso>::class.java)
        assertTrue(casos.size >= 9)
        casos.forEach { caso ->
            val (notas, devolucoes) = caso.docs.filter { !it.cancelada }.partition { it.tipo == "nota" }
            conciliadas(1, *devolucoes.mapNotNull { it.conciliada }.toIntArray())
            val (comSaque, semSaque) = devolucoes.partition { it.saque > 0 }
            sap(notas.map { nota(it.id, it.qtd, it.entrega, it.marcada, it.item) },
                semSaque.map { devolucao(it.id, it.qtd, it.base, it.item) }, comSaque.map { devolucao(it.id, it.qtd, it.base, it.item) })
            val entregas = service.entregas(1)
            assertTrue(contrato(caso.entregue.toDouble()).tudoEntregue(entregas), caso.caso)
            assertNull(contrato(caso.entregue.toDouble()).statusRegredido(entregas), caso.caso)
            assertEquals(Status.aberto, contrato(caso.entregue + 1.0).statusRegredido(entregas), caso.caso)
        }
    }

    @Test
    fun `100 - devolucao sem documento base conta pela conciliacao com a nota`() {
        conciliadas(100, 1)
        sap(notas = listOf(nota(1, 1000), nota(3, 1000)), devolucoes = listOf(devolucao(2, 1000, base = null)))
        val entregas = service.entregas(100)
        assertEquals(listOf(1), entregas.filter { it.devolvidaSemBase }.map { it.docEntry })
        assertTrue(contrato(1000.0).tudoEntregue(entregas))
        assertFalse("devolvidaSemBase" in br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().writeValueAsString(entregas.first()))
    }

    @Test
    fun `devolucao com documento base nao consulta a conciliacao`() {
        sap(notas = listOf(nota(1, 40), nota(3, 22)), devolucoes = listOf(devolucao(2, 22, base = 1)))
        service.entregas(394)
        org.mockito.kotlin.verifyNoInteractions(odbc)
    }

    @Test
    fun `entrega acima do contratado nao conclui nem reabre`() {
        conciliadas(100)
        sap(notas = listOf(nota(1, 1000), nota(3, 1000)), devolucoes = listOf(devolucao(2, 1000, base = null)))
        val entregas = service.entregas(100)
        assertFalse(contrato(1000.0).tudoEntregue(entregas))
        assertNull(contrato(1000.0).statusRegredido(entregas))
    }

    @Test
    fun `revisao lista so o contrato em que falta entregar e informa o item de apropriacao`() {
        fun linha(contrato: Int, contratado: String, entregue: String) = mapOf("DocEntry" to contrato, "DocNum" to contrato,
            "Status" to "entregue", "Item" to "A", "Contratado" to contratado, "Entregue" to entregue)
        whenever(odbc.consultar(any(), eq(mapOf("apropriacao" to "ADT")), any()))
            .thenReturn(QueryResponse(rows = listOf(linha(585, "12", "10"), linha(100, "1000", "2000"), linha(745, "160", "160"))))
        assertEquals(listOf(585), service.revisar().map { it.contrato })
    }

    @Test
    fun `SQLs de saldo limitam a devolucao ao que voltou`() {
        listOf("saldo-itens-contrato", "contratos-com-saldo", "contratos-status-revisao", "correcao-pendencias-entregas").forEach {
            val sql = Files.readString(Path.of("src/main/resources/odbc/$it.sql"))
            assertTrue("SUM(\"Notas\") - LEAST(SUM(\"Devolvido\"), SUM(\"Voltou\"))" in sql, it)
        }
    }
}
