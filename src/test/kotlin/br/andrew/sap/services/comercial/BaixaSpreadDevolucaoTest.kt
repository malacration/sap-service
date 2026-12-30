package br.andrew.sap.services.comercial

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

class BaixaSpreadDevolucaoTest {
    private val invoices = mock<InvoiceService>()
    private val journals = mock<JournalEntriesService>()
    private val adiantamentos = mock<DownPaymentService>()
    private val odbc = mock<OdbcClient>()
    private val contratos = mock<ContratoVendaFuturaService>()

    @Test
    fun `baixa calcula somente saldo mantido apos devolucao parcial`() {
        assertEquals(BigDecimal("60.00"), SaldoEntregaAposDevolucoes.calcular(BigDecimal("100.00"), BigDecimal("40.00")))
    }

    @Test
    fun `devolucao total nao deixa valor para baixa`() {
        assertEquals(BigDecimal("0.00"), SaldoEntregaAposDevolucoes.calcular(BigDecimal("100.00"), BigDecimal("100.00")))
    }

    @Test
    fun `devolucao maior que nota falha fechado`() {
        assertThrows<IllegalArgumentException> {
            SaldoEntregaAposDevolucoes.calcular(BigDecimal("100.00"), BigDecimal("100.01"))
        }
    }

    @Test
    fun `consulta soma somente ORIN nao cancelada baseada na nota`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/devolucao-entrega-total-devolvido.sql"))
        assertTrue(sql.contains("devolucao.\"CANCELED\" = 'N'"))
        assertTrue(sql.contains("linha.\"BaseType\" = 13"))
        assertTrue(sql.contains("linha.\"BaseEntry\" = :nota"))
    }

    @Test
    fun `pendencia de baixa mostra somente saldo nao devolvido`() {
        val nota = Invoice("C1", null, listOf(Product("A", "1", "100.00")), "2").also {
            it.docEntry = 10; it.docNum = "100"; it.U_venda_futura = 658; it.DocTotal = "100.00"; it.Cancelled = Cancelled.tNO
            it.U_vf_estornada = 1
        }
        whenever(invoices.getAll(eq(Invoice::class.java), any())).thenReturn(listOf(nota))
        whenever(odbc.consultar(any(), any(), eq(5000))).thenReturn(QueryResponse())
        val vfet = JournalEntry(listOf(JournalEntryLines("1.1.2.01", 100.0, 0.0, 2)), "VFET").also {
            it.TransactionCode = TransactionCodeTypes.VFET.toString(); it.Reference = "100"
        }
        whenever(journals.getAll(eq(JournalEntry::class.java), any())).thenReturn(listOf(vfet))
        whenever(odbc.consultar(any(), any(), eq(1))).thenReturn(QueryResponse(rows = listOf(mapOf("Devolvido" to "40.00"))))
        whenever(adiantamentos.adiantamentosAbertos(any<Invoice>())).thenReturn(listOf(
            DownPayment("C1", null, listOf(), "2").also { it.docEntry = 20; it.DocTotal = "60.00" }
        ))
        val service = BaixaSpreadVendaFuturaService(
            invoices, journals, adiantamentos, mock(), odbc, mock(), contratos, mock(),
            "1.1.2.01", "4.9.9.01", BigDecimal("1.00")
        )

        val pendente = service.listarPendentes(658).single()

        assertEquals(BigDecimal("60.00"), pendente.ValorNota)
        assertEquals(BigDecimal("60.00"), pendente.ValorAplicavel)
    }

    @Test
    fun `baixa manual adquire a trava do contrato antes de validar a gravacao`() {
        val nota = Invoice("C1", null, listOf(), "2").also {
            it.docEntry = 10; it.docNum = "100"; it.U_venda_futura = 658
        }
        val pagina = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota)))
        whenever(invoices.getById(10)).thenReturn(pagina)
        val trava = mock<TravaContratoVendaFutura>()
        whenever(trava.executar<BaixaSpreadResultado>(eq(658), any())).doAnswer {
            it.getArgument<((() -> Unit) -> BaixaSpreadResultado)>(1).invoke { }
        }
        val service = BaixaSpreadVendaFuturaService(
            invoices, journals, adiantamentos, mock(), odbc, mock(), contratos, trava,
            "1.1.2.01", "4.9.9.01", BigDecimal("1.00")
        )

        assertThrows<Exception> { service.baixarComSpread(10, BigDecimal.ZERO, "admin") }

        verify(trava).executar<BaixaSpreadResultado>(eq(658), any())
    }

    @Test
    fun `baixa manual aceita ate um real`() {
        val limite = BaixaSpreadVendaFuturaService::class.java.declaredConstructors.flatMap { it.parameters.toList() }
            .mapNotNull { it.getAnnotation(org.springframework.beans.factory.annotation.Value::class.java)?.value }.single { "spread" in it && "maximo" in it }
        assertEquals("\${venda-futura.spread-baixa-maximo:1.00}", limite)
        val nota = Invoice("C1", null, listOf(), "2").also { it.docEntry = 10; it.docNum = "100"; it.U_venda_futura = 658; it.Cancelled = Cancelled.tYES }
        whenever(invoices.getById(10)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota))))
        fun recusa(valor: String, configurado: String = "1.00") = assertThrows<Exception> {
            BaixaSpreadVendaFuturaService(invoices, journals, adiantamentos, mock(), odbc, mock(), contratos, travaLocal(),
                "1.1.2.01", "4.9.9.01", BigDecimal(configurado)).baixarComSpread(10, BigDecimal(valor), "admin")
        }.message!!
        listOf("1.01", "0", "-0.01").forEach { assertTrue("no máximo ${BigDecimal("1.00").emReais()}" in recusa(it), it) }
        // dentro do limite passa para a conferencia seguinte: a nota cancelada
        listOf("1.00", "0.72", "0.32", "0.01").forEach { assertTrue("está cancelada" in recusa(it), it) }
        // a propriedade so diminui o teto de um real
        listOf("1.01", "1.50", "2.00").forEach { assertTrue("no máximo ${BigDecimal("1.00").emReais()}" in recusa(it, "2.00"), it) }
        assertTrue("está cancelada" in recusa("1.00", "2.00"))
        assertTrue("no máximo ${BigDecimal("0.50").emReais()}" in recusa("0.51", "0.50"))
        assertTrue("está cancelada" in recusa("0.50", "0.50"))
    }

    /** [bruto]: produtos do contrato antes de arredondar; nulo = o SAP nao respondeu. Devolve a perda lancada e o que foi sacado. */
    private fun baixar(total: String, pago: String, spread: String, bruto: String? = total, maximo: String = "1.00"): Pair<JournalEntry?, BigDecimal> {
        val nota = Invoice("C1", null, listOf(Product("A", "1", total).also { it.CostingCode = "1"; it.CostingCode2 = "2" }), "2").also {
            it.docEntry = 10; it.docNum = "100"; it.U_venda_futura = 477; it.DocTotal = total; it.Cancelled = Cancelled.tNO
        }
        whenever(invoices.getById(10)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota))))
        whenever(journals.getAll(eq(JournalEntry::class.java), any())).thenReturn(listOf(lancamento(5, TransactionCodeTypes.VFET)))
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse())
        whenever(odbc.consultar(any(), any(), eq(1))).thenReturn(QueryResponse(rows = listOf(mapOf("Devolvido" to "0"))))
        whenever(odbc.consultar(any(), eq(mapOf("contrato" to 477)), eq(2))).thenReturn(QueryResponse(rows = listOf(mapOf("Adiantado" to pago))))
        val contrato = bruto?.let { Contrato(1, "C1", mutableListOf(Item("A", "Produto", it.toDouble(), 1.0, it.toDouble(), 0.0, 0.0, "SC")), 7, "Cliente", 2) }
        whenever(contratos.getById(477)).thenReturn(OData(linkedMapOf("value" to (contrato?.let(OData().mapper::writeValueAsString) ?: ""))))
        whenever(adiantamentos.adiantamentosAbertos(any<Invoice>())).thenReturn(listOf(
            DownPayment("C1", null, listOf(), "2").also { it.docEntry = 20; it.DocTotal = pago }))
        val partidas = mock<br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService>()
        whenever(partidas.partidasRedutora(10, 5)).thenReturn(listOf(br.andrew.sap.services.comercial.devolucao.v2.PartidaRedutora(
            "VFET", 5, 1, "C1", BigDecimal(total), BigDecimal.ZERO)))
        var ajuste: JournalEntry? = null
        var sacado = BigDecimal.ZERO
        val apropriacao = mock<ApropriacaoVendaFuturaService>(defaultAnswer = {
            if (it.method.name.startsWith("conciliar")) {
                ajuste = it.arguments.filterIsInstance<JournalEntry>().getOrNull(1)
                sacado = it.arguments.filterIsInstance<List<*>>().first()
                    .sumOf { s -> (s as br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw).grossAmountToDraw!! }
                Invoice("C1", null, listOf(), "2")
            } else null
        })
        BaixaSpreadVendaFuturaService(invoices, journals, adiantamentos, apropriacao, odbc, partidas, contratos, travaLocal(),
            "1.1.2.01", "4.9.9.01", BigDecimal(maximo)).baixarComSpread(10, BigDecimal(spread), "admin")
        return ajuste to sacado
    }

    /** Contratos 477 e 612: o cliente pagou 0,72 e 0,32 a menos. Se pagou a mais, nada e baixado e a sobra fica no adiantamento. */
    @Test
    fun `so o que o cliente pagou a menos vira perda, a sobra dele nunca`() {
        listOf(Triple("16812.72", "16812.00", 0.72), Triple("3150.32", "3150.00", 0.32), Triple("100.00", "99.00", 1.0)).forEach { (total, pago, perda) ->
            val (ajuste, sacado) = baixar(total, pago, "1.00")
            assertEquals(listOf("4.9.9.01" to perda), ajuste!!.journalEntryLines.filter { it.debit > 0 }.map { it.AccountCode to it.debit })
            assertEquals(0, BigDecimal(pago).compareTo(sacado))
        }
        val (ajuste, sacado) = baixar("100.00", "100.72", "1.00")
        assertEquals(null, ajuste)
        assertEquals(0, BigDecimal("100.00").compareTo(sacado), "os 0,72 continuam no adiantamento do cliente")
        assertThrows<Exception> { baixar("100.00", "98.99", "1.00") }
        assertThrows<Exception> { baixar("101.50", "100.00", "1.50", maximo = "2.00") }
        // contrato todo pago, titulo ainda a emitir ou falta que nao deu para ler: vale o limite de 0,10
        listOf("0.00", "-0.50", "0.71", "5000.00", null).forEach { falta ->
            val bruto = falta?.let { BigDecimal("100.00").add(BigDecimal(it)).toPlainString() }
            assertTrue("pagou menos" in assertThrows<Exception> { baixar("100.72", "100.00", "1.00", bruto) }.message!!, falta)
            assertEquals(0.1, baixar("100.10", "100.00", "1.00", bruto).first!!.journalEntryLines.sumOf { it.debit })
        }
    }

    /** O total do contrato arredonda o meio centavo para baixo na emissao dos titulos: a falta sai desse total, nao do bruto. */
    @Test
    fun `a falta usa o total arredondado da emissao, dos dois lados de dez centavos e de um real`() {
        fun perda(nota: String, bruto: String) = baixar(nota, "100.00", "1.00", bruto).first!!.journalEntryLines.sumOf { it.debit }
        fun recusada(nota: String, bruto: String) =
            assertTrue("pagou menos" in assertThrows<Exception> { baixar(nota, "100.00", "1.00", bruto) }.message!!, "$nota de $bruto")
        // 100,105 foi emitido por 100,10: faltam 0,10, e a nota de 100,11 perderia um centavo que o desconto nao cobre
        assertEquals(0.10, perda("100.10", "100.105"))
        recusada("100.11", "100.105")
        assertEquals(0.11, perda("100.11", "100.106"))
        // 101,005 foi emitido por 101,00: falta 1,00, dentro do teto; 101,006 foi por 101,01 e passa dele
        assertEquals(1.0, perda("101.00", "101.005"))
        recusada("101.00", "101.006")
    }

    @Test
    fun `consulta soma so adiantamento valido do contrato`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/contrato-total-adiantado.sql"))
        assertTrue(sql.contains("p.\"CANCELED\" = 'N'") && sql.contains("NOT EXISTS") && sql.contains("devolucao.\"CANCELED\" = 'N'"))
        assertTrue(sql.contains("AS \"Adiantado\""))
    }

    private fun lancamento(id: Int, tipo: TransactionCodeTypes, filial: Int = 2) =
        JournalEntry(listOf(JournalEntryLines("1.1.2.01", 100.0, 0.0, filial)), tipo.toString()).also {
            it.JdtNum = id; it.TransactionCode = tipo.toString(); it.Reference = "100"
        }

    private fun pendentes(lancamentos: List<JournalEntry>, estornados: List<Int>): Int {
        val nota = Invoice("C1", null, listOf(Product("A", "1", "100.00")), "2").also {
            it.docEntry = 10; it.docNum = "100"; it.U_venda_futura = 658; it.DocTotal = "100.00"; it.Cancelled = Cancelled.tNO
        }
        whenever(invoices.getAll(eq(Invoice::class.java), any())).thenReturn(listOf(nota))
        whenever(journals.getAll(eq(JournalEntry::class.java), any())).thenReturn(lancamentos)
        whenever(odbc.consultar(any(), any(), eq(1))).thenReturn(QueryResponse(rows = listOf(mapOf("Devolvido" to "0"))))
        whenever(odbc.consultar(any(), eq(emptyMap()), eq(5000))).thenReturn(QueryResponse())
        whenever(odbc.consultar(any(), eq(mapOf("referencias" to listOf("100"))), eq(5000)))
            .thenReturn(QueryResponse(rows = estornados.map { mapOf("TransId" to it) }))
        whenever(adiantamentos.adiantamentosAbertos(any<Invoice>())).thenReturn(listOf(
            DownPayment("C1", null, listOf(), "2").also { it.docEntry = 20; it.DocTotal = "100.00" }))
        return BaixaSpreadVendaFuturaService(invoices, journals, adiantamentos, mock(), odbc, mock(), contratos, mock(),
            "1.1.2.01", "4.9.9.01", BigDecimal("1.00")).listarPendentes(658).size
    }

    @Test
    fun `VFEC valido da filial tira a nota da lista, estornado ou de outra filial nao`() {
        val vfet = lancamento(1, TransactionCodeTypes.VFET)
        val vfec = lancamento(2, TransactionCodeTypes.VFEC)
        assertEquals(0, pendentes(listOf(vfet, vfec), listOf()))
        assertEquals(1, pendentes(listOf(vfet, vfec, lancamento(3, TransactionCodeTypes.VFEC)), listOf(2, 3)))
        assertEquals(1, pendentes(listOf(vfet, lancamento(2, TransactionCodeTypes.VFEC, filial = 11)), listOf()))
    }

    @Test
    fun `VFET estornado nao serve para a baixa`() {
        assertEquals(0, pendentes(listOf(lancamento(1, TransactionCodeTypes.VFET)), listOf(1)))
    }
}
