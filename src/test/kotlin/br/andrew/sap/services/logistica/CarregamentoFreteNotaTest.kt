package br.andrew.sap.services.logistica

import br.andrew.sap.controllers.logistica.CarregamentoController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.AdditionalExpenses
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.sistema.SequenceCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.CalculoDesoneradoPedido
import br.andrew.sap.services.documents.DeliveryService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import java.math.BigDecimal

/** A nota da ordem leva so o frete do pedido ainda nao cobrado. Valores do pedido de teste da homologacao (595,30 com 30,00 de frete). */
class CarregamentoFreteNotaTest {

    private fun linha(num: Int, total: Double, desonerado: Double, negociado: Double, ordem: Int) = JacksonMappers.plain().readValue("""
        {"ItemCode":"I$num","Quantity":2,"UnitPrice":${total / 2},"LineTotal":$total,"LineNum":$num,"DocEntry":7,
         "U_ORD_CARREGAMENTO":$ordem,"LineStatus":"bost_Open","U_preco_negociado":$negociado,
         "LineTaxJurisdictions":[{"TaxAmount":$desonerado,"Unencumbered":"tYES"}]}
    """.trimIndent(), DocumentLines::class.java)

    private fun despesa(valor: Double, codigo: Int = 1, linha: Int = 0, negociado: Double? = valor) =
        AdditionalExpenses(codigo, valor).also { it.LineNum = linha; it.U_frete_negociado = negociado; it.DistributionRule = "R1" }

    /** Linha 0 = 322,04 e linha 1 = 243,26 liquidos. */
    private fun pedido(vararg despesas: AdditionalExpenses = arrayOf(despesa(30.0)), ordem0: Int = 5, ordem1: Int = 5, total: String = "595.30") =
        OrderSales("C1", null, listOf(linha(0, 400.05, 78.01, 161.02, ordem0), linha(1, 302.19, 58.93, 121.63, ordem1)), "2").also {
            it.DocEntry = "7"; it.docNum = "97"; it.docObjectCode = DocumentTypes.oOrders; it.DocumentStatus = DocumentStatus.bost_Open
            it.DocTotal = total
            it.documentAdditionalExpenses.addAll(despesas)
        }

    private fun frete(valor: String, misturado: Boolean = false) = FreteCobrado(BigDecimal(valor), misturado)

    private fun valores(p: OrderSales, cobrado: String) = CarregamentoService.despesasDaNota(p, frete(cobrado)).map { it.expenseCode to it.LineTotal }

    @Test
    fun `primeira nota leva o frete inteiro, igual ao do pedido`() {
        val d = CarregamentoService.despesasDaNota(pedido(), frete("0")).single()
        assertEquals(listOf(1, 30.0, 30.0, "R1", "aedm_RowTotal"), listOf(d.expenseCode, d.LineTotal, d.U_frete_negociado, d.DistributionRule, d.distributionMethod))
        assertEquals(listOf(17, 7, 0), listOf(d.BaseDocType, d.BaseDocEntry, d.BaseDocLine))
        assertNull(d.LineNum)
    }

    @Test
    fun `as proximas levam so o que falta, muitas vezes nada`() {
        assertEquals(listOf(1 to 7.5), valores(pedido(), "22.50"))
        assertTrue(valores(pedido(), "30.00").isEmpty())
        assertEquals(listOf(1 to 0.01), valores(pedido(), "29.99"))
    }

    @Test
    fun `nunca abaixo de zero nem acima do frete do pedido`() {
        assertTrue(valores(pedido(), "60.00").isEmpty())
        assertEquals(listOf(1 to 30.0), valores(pedido(), "-15.00"))
    }

    @Test
    fun `frete mudado no pedido depois da primeira nota cobra so a diferenca`() {
        assertEquals(listOf(1 to 20.0), valores(pedido(despesa(50.0)), "30.00"))
        assertTrue(valores(pedido(despesa(20.0)), "30.00").isEmpty())
    }

    @Test
    fun `com varias despesas abate na ordem delas e o total e sempre o que falta`() {
        val p = pedido(despesa(30.0), despesa(10.0, codigo = 2, linha = 1, negociado = null))
        assertEquals(listOf(1 to 30.0, 2 to 10.0), valores(p, "0"))
        assertEquals(listOf(1 to 5.0, 2 to 10.0), valores(p, "25.00"))
        assertEquals(listOf(2 to 5.0), valores(p, "35.00"))
        assertTrue(valores(p, "40.00").isEmpty())
    }

    @Test
    fun `frete majorado pelo desonerado encolhe junto com o negociado`() {
        val d = CarregamentoService.despesasDaNota(pedido(despesa(222.22, negociado = 180.0)), frete("111.11")).single()
        assertEquals(listOf(111.11, 90.0), listOf(d.LineTotal, d.U_frete_negociado))
    }

    @Test
    fun `despesa que o SAP ja fechou com saldo vai sem ligacao`() {
        val p = pedido(despesa(30.0).also { it.Status = "bost_Close" }, despesa(20.0, linha = 1).also { it.Status = "bost_Open" })
        assertEquals(listOf(Triple(20.0, null, null), Triple(20.0, 7, 1)),
            CarregamentoService.despesasDaNota(p, frete("10.00")).map { Triple(it.LineTotal, it.BaseDocEntry, it.BaseDocLine) })
    }

    @Test
    fun `pedido com desconto de cabecalho manda o frete sem ligacao, com o mesmo valor`() {
        //Com a ligacao o SAP recalcula o desconto: nota de 499,19 para pedido de 522,23.
        listOf("60.84", "0.02", "-0.02").forEach { desconto ->
            val p = pedido().also { it.totalDiscount = desconto }
            val d = CarregamentoService.despesasDaNota(p, frete("0")).single()
            assertEquals(listOf(30.0, 30.0, "R1"), listOf(d.LineTotal, d.U_frete_negociado, d.DistributionRule))
            assertEquals(listOf(null, null, null), listOf(d.BaseDocType, d.BaseDocEntry, d.BaseDocLine))
            assertTrue(valores(p, "30.00").isEmpty(), "o frete ja cobrado continua fora da nota")
        }
        assertEquals(7, CarregamentoService.despesasDaNota(pedido().also { it.totalDiscount = "0.0" }, frete("0")).single().BaseDocEntry)
    }

    @Test
    fun `nota de pedido com desconto leva o desconto, o PIX e o frete sem ligacao`() {
        val n = gerar(pedido(total = "595.28").also { it.totalDiscount = "0.02" }, pix = "1000.00") { mapOf(7 to frete("0")) }.first.single()
        assertEquals(0.002731, n.discountPercent)
        assertEquals(listOf("595.28"), n.abatido())
        assertFalse(JacksonMappers.kotlin().writeValueAsString(n).contains("BaseDoc"))
    }

    @Test
    fun `status da despesa e lido do SAP e nunca devolvido`() {
        val d = JacksonMappers.kotlin().readValue("""{"ExpenseCode":1,"LineTotal":30.0,"LineNum":0,"Status":"bost_Close"}""", AdditionalExpenses::class.java)
        assertEquals("bost_Close", d.Status)
        assertFalse(JacksonMappers.kotlin().writeValueAsString(d).contains("Status"))
    }

    @Test
    fun `calcular a nota nao muda as despesas do pedido`() {
        val p = pedido()
        CarregamentoService.despesasDaNota(p, frete("22.50"))
        assertEquals(30.0, p.documentAdditionalExpenses.single().LineTotal)
        assertNull(p.documentAdditionalExpenses.single().BaseDocEntry)
    }

    private fun servicoCom(vararg linhas: Map<String, Any?>, truncado: Boolean = false): CarregamentoService {
        val odbc = mock<OdbcClient> { on { consultar(any(), any(), any()) } doReturn QueryResponse(listOf(), linhas.toList(), linhas.size, truncado, 1) }
        return CarregamentoService(mock(), mock(), mock(), odbc, mock(), mock(), mock(), mock(), CarregamentoUtilizacoes(listOf(9)))
    }

    @Test
    fun `le o cobrado de cada pedido e nao aceita resposta cortada`() {
        val linha = mapOf("Pedido" to "7.0", "Cobrado" to "22.500000", "Misturados" to "0")
        val lido = servicoCom(linha).fretesCobrados(listOf(7, 8))
        assertEquals(setOf(7), lido.keys)
        assertEquals(0, BigDecimal("22.5").compareTo(lido.getValue(7).valor))
        assertFalse(lido.getValue(7).misturado)
        assertThrows<IllegalStateException> { servicoCom(linha, truncado = true).fretesCobrados(listOf(7)) }
        assertThrows<Exception> { servicoCom(linha + ("Cobrado" to null)).fretesCobrados(listOf(7)) }
    }

    private lateinit var ultimoServico: CarregamentoService

    /** Gera as notas da ordem 5 pelo endpoint. [cobrado] e o que o SAP responde. */
    private fun gerar(p: OrderSales, pix: String? = null, trava: br.andrew.sap.services.comercial.TravaContratoVendaFutura = travaLocal(),
                      outro: OrderSales? = null, notasDaOrdem: List<Document> = listOf(), freteDesonerado: () -> Map<Int, Map<Int, BigDecimal>> = { emptyMap() },
                      comDestino: () -> Set<Pair<Int, Int>> = { emptySet() },
                      cobrado: () -> Map<Int, FreteCobrado>): Pair<List<Document>, String> {
        val servico = mock<CarregamentoService> {
            on { getById("5") } doReturn OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto"))
            on { planoDeGeracao(5) } doReturn PlanoDeGeracao(listOfNotNull(p, outro).flatMap { o ->
                o.DocumentLines.filter { it.U_ORD_CARREGAMENTO == 5 }.map { it.DocEntry!! to it.LineNum!! } }.toSet(), listOf(), listOf())
            on { getByIdComEtag(5) } doReturn (OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")) to "e")
            on { linhasComDestino(any()) } doAnswer { comDestino() }
            on { fretesDesonerados(any()) } doAnswer { freteDesonerado() }
            on { procuraSequenceCode(any()) } doReturn listOf(SequenceCode(1))
            on { pixPagosPorPedido(any()) } doReturn (pix?.let { mapOf(7 to listOf(PixPagoDoPedido(10, 1010, BigDecimal(it)))) } ?: emptyMap())
            on { fretesCobrados(any()) } doAnswer { cobrado() }
        }
        val notas = mock<InvoiceService> { on { getAll(eq(Document::class.java), any<Filter>()) } doReturn notasDaOrdem }
        val entregas = mock<DeliveryService> { on { getAll(eq(Document::class.java), any<Filter>()) } doReturn listOf() }
        val pedidos = mock<OrdersService> { on { getAll(eq(OrderSales::class.java), any<Filter>()) } doReturn listOfNotNull(p, outro) }
        val lote = argumentCaptor<BatchList>()
        val batch = mock<BatchService> { on { run(any<BatchList>()) } doReturn listOf() }
        val c = CarregamentoController(servico, mock(), notas, entregas, pedidos, batch, mock(), mock(), mock(), mock(), mock(), true)
        c.travaCarregamento = trava
        c.desonerado = mock<CalculoDesoneradoPedido> { on { calculaNaFilial(any()) } doReturn true }
        val resposta = runCatching { c.saveForAngular(5, listOf(), null) }
        ultimoServico = servico
        val texto = resposta.exceptionOrNull()?.message ?: resposta.getOrNull()?.body.toString()
        if (mockingDetails(batch).invocations.isEmpty()) return emptyList<Document>() to texto
        verify(batch, atLeastOnce()).run(lote.capture())
        return lote.firstValue.filter { it.method == BatchMethod.POST }.map { it.payload as Document } to texto
    }

    private fun Document.abatido() = downPaymentsToDraw!!.map { it.grossAmountToDraw.toString() }

    @Test
    fun `nota unica continua igual, com o PIX no total do pedido`() {
        val n = gerar(pedido(), pix = "1000.00") { mapOf(7 to frete("0")) }.first.single()
        assertEquals(listOf(30.0), n.documentAdditionalExpenses.map { it.LineTotal })
        assertEquals(listOf("595.30"), n.abatido())
    }

    @Test
    fun `segunda nota vai sem frete e o PIX abate o total sem ele`() {
        val n = gerar(pedido(ordem0 = 4), pix = "1000.00") { mapOf(7 to frete("30.00")) }.first.single()
        assertTrue(n.documentAdditionalExpenses.isEmpty())
        assertEquals(listOf("243.26"), n.abatido())
        assertFalse(JacksonMappers.kotlin().writeValueAsString(n).contains("BaseDocEntry"))
    }

    @Test
    fun `nota com parte do frete, depois de devolucao parcial`() {
        val n = gerar(pedido(ordem0 = 4), pix = "1000.00") { mapOf(7 to frete("22.50")) }.first.single()
        assertEquals(listOf(7.5), n.documentAdditionalExpenses.map { it.LineTotal })
        assertEquals(listOf("250.76"), n.abatido())
        val corpo = JacksonMappers.kotlin().writeValueAsString(n)
        assertTrue(corpo.contains("\"BaseDocType\":17") && corpo.contains("\"BaseDocLine\":0"), corpo)
    }

    @Test
    fun `nota com todas as linhas mas sem o frete nao usa o total do pedido no PIX`() {
        assertEquals(listOf("565.30"), gerar(pedido(), pix = "1000.00") { mapOf(7 to frete("30.00")) }.first.single().abatido())
    }

    @Test
    fun `nota com todas as linhas mas sem o frete recalcula o desconto que falta para o negociado`() {
        // 300,00 sem desonerado abatido, negociado 250,00, frete 30,00 ja cobrado: o desconto continua 50,00
        fun semAbate(num: Int, total: Double, negociado: Double) = linha(num, total, 0.0, negociado, 5).also { it.LineTaxJurisdictions = emptyList() }
        val p = OrderSales("C1", null, listOf(semAbate(0, 200.0, 80.0), semAbate(1, 100.0, 45.0)), "2").also {
            it.DocEntry = "7"; it.docNum = "97"; it.docObjectCode = DocumentTypes.oOrders; it.DocumentStatus = DocumentStatus.bost_Open
            it.discountPercent = 15.1515; it.totalDiscount = "50.00"; it.DocTotal = "280.00"; it.documentAdditionalExpenses.add(despesa(30.0))
        }
        val n = gerar(p, pix = "1000.00") { mapOf(7 to frete("30.00")) }.first.single()
        assertEquals(16.666667, n.discountPercent)
        assertEquals(listOf("250.00"), n.abatido())
    }

    @Test
    fun `frete majorado entra no PIX pelo valor negociado`() {
        val p = pedido(despesa(222.22, negociado = 180.0), ordem0 = 4, total = "745.30")
        assertEquals(listOf("423.26"), gerar(p, pix = "1000.00") { mapOf(7 to frete("0")) }.first.single().abatido())
    }

    @Test
    fun `desonerado do frete sem valor negociado sai do PIX`() {
        // frete 360,00 a 19%: 68,40 de desonerado, distribuido pelo valor das linhas (38,96 na linha 0 e 29,44 na linha 1)
        val porLinha = mapOf(7 to mapOf(0 to BigDecimal("38.96"), 1 to BigDecimal("29.44")))
        listOf(null, 0.0).forEach { negociado ->
            fun p() = pedido(despesa(360.0, negociado = negociado), ordem0 = 4, total = "856.90")
            // 243,26 da linha 1 + 360,00 - 68,40
            assertEquals(listOf("534.86"), gerar(p(), pix = "1000.00", freteDesonerado = { porLinha }) { mapOf(7 to frete("0")) }.first.single().abatido())
            // metade do frete ja cobrada: metade do desonerado
            assertEquals(listOf("389.06"), gerar(p(), pix = "1000.00", freteDesonerado = { porLinha }) { mapOf(7 to frete("180.00")) }.first.single().abatido())
            // produto isento de um lado: 19% so na linha 0, e a nota da linha 1 nao tem o que abater
            assertEquals(listOf("603.26"), gerar(p(), pix = "1000.00", freteDesonerado = { mapOf(7 to mapOf(0 to BigDecimal("38.96"))) }) { mapOf(7 to frete("0")) }.first.single().abatido())
        }
    }

    @Test
    fun `desonerado do frete so e lido com PIX e frete sem negociado, e sem ele nada sai`() {
        val fora = { throw IllegalStateException("sap-odbc fora") }
        fun semNegociado() = pedido(despesa(30.0, negociado = null))
        assertEquals(1, gerar(semNegociado(), freteDesonerado = { mapOf(7 to mapOf(0 to BigDecimal.ONE)) }) { mapOf(7 to frete("0")) }.first.size)
        verify(ultimoServico).fretesDesonerados(listOf())
        gerar(pedido(), pix = "10.00") { mapOf(7 to frete("0")) }
        verify(ultimoServico).fretesDesonerados(listOf())
        val (notas, recusa) = gerar(semNegociado(), pix = "10.00", freteDesonerado = fora) { mapOf(7 to frete("0")) }
        assertTrue(notas.isEmpty())
        assertTrue(recusa.contains("quanto do frete já foi cobrado"), recusa)
    }

    @Test
    fun `le o desonerado do frete por pedido e linha`() {
        val lido = servicoCom(mapOf("Pedido" to "7.0", "Linha" to "0", "Desonerado" to "42.260000"), mapOf("Pedido" to "7.0", "Linha" to "1.0", "Desonerado" to "26.14"))
            .fretesDesonerados(listOf(7))
        assertEquals(setOf(0, 1), lido.getValue(7).keys)
        assertEquals(0, BigDecimal("42.26").compareTo(lido.getValue(7).getValue(0)))
        assertThrows<IllegalStateException> { servicoCom(truncado = true).fretesDesonerados(listOf(7)) }
    }

    private fun entregaVf(ordem0: Int = 4, vararg despesas: AdditionalExpenses = arrayOf(despesa(30.0))) =
        pedido(*despesas, ordem0 = ordem0).also { it.U_venda_futura = 22; it.U_entrega_vf = 1 }

    private fun outroPedido() = OrderSales("C2", null, listOf(linha(0, 100.0, 0.0, 50.0, 5).also { it.DocEntry = 8 }), "2").also {
        it.DocEntry = "8"; it.docNum = "98"; it.docObjectCode = DocumentTypes.oOrders; it.DocumentStatus = DocumentStatus.bost_Open; it.DocTotal = "100.00"
    }

    @Test
    fun `venda futura dividida em duas ordens fica de fora e a nota do outro pedido sai`() {
        val (notas, recusa) = gerar(entregaVf(), outro = outroPedido()) { mapOf(7 to frete("0")) }
        assertEquals(listOf("C2"), notas.map { it.CardCode })
        assertTrue(recusa.contains("As outras notas e entregas da ordem foram geradas. O Pedido 97 é de venda futura"), recusa)
        assertTrue(recusa.contains("Importar notas e entregas do SAP"), recusa)
    }

    @Test
    fun `sozinha na ordem nada e enviado, e o texto depende de a ordem ainda poder ser editada`() {
        val (nenhuma, recusa) = gerar(entregaVf()) { mapOf(7 to frete("0")) }
        assertTrue(nenhuma.isEmpty())
        assertTrue(recusa.contains("Nenhuma nota foi gerada.") && recusa.contains("em uma única ordem de carregamento"), recusa)
        val emitida = OrderSales("C2", null, listOf(), "2").also { it.docNum = "500" }
        val (nova, segunda) = gerar(entregaVf(), notasDaOrdem = listOf(emitida)) { mapOf(7 to frete("0")) }
        assertTrue(nova.isEmpty())
        assertTrue(segunda.contains("Importar notas e entregas do SAP"), segunda)
    }

    @Test
    fun `produto que nao entra mais em ordem manda faturar no SAP, e nao juntar tudo em uma ordem`() {
        fun texto(destino: () -> Set<Pair<Int, Int>>) = gerar(entregaVf(), comDestino = destino) { mapOf(7 to frete("0")) }.let { assertTrue(it.first.isEmpty()); it.second }
        listOf(texto { setOf(7 to 0) }, texto { throw IllegalStateException("sap-odbc fora") }).forEach {
            assertTrue(it.contains("Retire este pedido da ordem e fature o pedido no SAP, com o frete proporcional"), it)
            assertFalse(it.contains("em uma única ordem"), it)
        }
        // o destino e da linha desta ordem, e nao da que ficou de fora
        assertTrue(texto { setOf(7 to 1) }.contains("em uma única ordem de carregamento"))
        val dois = CarregamentoService.avisoFreteDividido(listOf(entregaVf(), outroPedido()).let { it }, comNotas = false, geradas = false).also { assertFalse("no SAP, com" in it) }
        assertTrue(dois.contains("Retire estes pedidos da ordem e coloque todos os produtos de cada um"), dois)
        val (a, b) = entregaVf() to outroPedido()
        val misto = CarregamentoService.avisoFreteDividido(listOf(a, b), comNotas = false, geradas = false, soNoSap = listOf(a))
        assertTrue(misto.endsWith("Retire o Pedido 98 da ordem e coloque todos os produtos dele em uma única ordem de carregamento. " +
            "Retire o Pedido 97 da ordem e fature o pedido no SAP, com o frete proporcional: um dos produtos não pode mais entrar em ordem de carregamento."), misto)
    }

    @Test
    fun `venda futura inteira, sem frete a cobrar ou pedido comum dividido seguem gerando`() {
        assertEquals(1, gerar(entregaVf(ordem0 = 5)) { mapOf(7 to frete("0")) }.first.size)
        assertEquals(1, gerar(entregaVf()) { mapOf(7 to frete("30.00")) }.first.size)
        assertEquals(1, gerar(entregaVf(4, *arrayOf<AdditionalExpenses>())) { emptyMap() }.first.size)
        assertEquals(1, gerar(pedido(ordem0 = 4)) { mapOf(7 to frete("0")) }.first.size)
        // a outra linha ja foi faturada: esta nota e a ultima do pedido
        assertEquals(1, gerar(entregaVf().also { it.DocumentLines[0].LineStatus = "bost_Close" }) { mapOf(7 to frete("15.00")) }.first.size)
    }

    @Test
    fun `sem conseguir ler o frete cobrado nenhuma nota sai`() {
        listOf<() -> Map<Int, FreteCobrado>>({ throw IllegalStateException("sap-odbc fora") }, { emptyMap() }).forEach { leitura ->
            val (notas, recusa) = gerar(pedido(), cobrado = leitura)
            assertTrue(notas.isEmpty())
            assertTrue(recusa.contains("quanto do frete já foi cobrado"), recusa)
        }
    }

    @Test
    fun `nota com frete de dois pedidos manda faturar no SAP`() {
        val (notas, recusa) = gerar(pedido()) { mapOf(7 to frete("30.00", misturado = true)) }
        assertTrue(notas.isEmpty())
        assertTrue(recusa.contains("Pedido 97") && recusa.contains("fature este pedido no SAP"), recusa)
    }

    @Test
    fun `pedido sem frete nao depende da consulta`() {
        val p = pedido(*arrayOf<AdditionalExpenses>(), total = "565.30")
        assertEquals(1, gerar(p) { emptyMap() }.first.size)
    }

    @Test
    fun `duas ordens com o mesmo pedido nao faturam ao mesmo tempo`() {
        val trava = travaLocal()
        val (notas, recusa) = trava.executarFaturamentoPedidos(listOf(7)) { gerar(pedido(), trava = trava) { mapOf(7 to frete("0")) } }
        assertTrue(notas.isEmpty())
        assertTrue(recusa.contains("sendo faturado em outra ordem"), recusa)
        assertEquals(1, gerar(pedido(), trava = trava) { mapOf(7 to frete("0")) }.first.size)
    }
}
