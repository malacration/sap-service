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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import java.math.BigDecimal

/** O desconto de cabecalho da nota da ordem. Os valores sao de pedidos de teste da homologacao (2026-12-29). */
class CarregamentoDescontoNotaTest {

    /** [desonerado] null = o codigo de imposto nao abate nada; 0.0 = marcado e zerado. */
    private fun linha(num: Int, total: Double, desonerado: Double?, negociado: Double?, fechada: Boolean = false, ordem: Int = 5, tipo: Int = 25): DocumentLines {
        val imposto = desonerado?.let { """{"TaxAmount":$it,"Unencumbered":"tYES","JurisdictionType":$tipo},""" } ?: ""
        return JacksonMappers.plain().readValue("""
            {"ItemCode":"I$num","Quantity":2,"UnitPrice":${total / 2},"LineTotal":$total,"LineNum":$num,"DocEntry":7,
             "U_ORD_CARREGAMENTO":$ordem,"LineStatus":"${if (fechada) "bost_Close" else "bost_Open"}","U_preco_negociado":$negociado,
             "LineTaxJurisdictions":[$imposto{"TaxAmount":4.00,"Unencumbered":"tNO"}]}
        """.trimIndent(), DocumentLines::class.java)
    }

    private fun pedido(vararg linhas: DocumentLines, percentual: Double? = null, desconto: String? = null, frete: Double = 0.0, total: String? = null) =
        OrderSales("C1", null, linhas.toList(), "2").also {
            it.DocEntry = "7"; it.docNum = "97"; it.docObjectCode = DocumentTypes.oOrders; it.DocumentStatus = DocumentStatus.bost_Open
            it.discountPercent = percentual; it.totalDiscount = desconto; it.DocTotal = total
            if (frete > 0) it.documentAdditionalExpenses.add(AdditionalExpenses.frete(frete))
        }

    private fun nota(pedido: OrderSales, vararg linhas: Int) =
        OrderSales("C1", null, pedido.DocumentLines.filter { it.LineNum!! in linhas }, "2").also {
            it.documentAdditionalExpenses = pedido.documentAdditionalExpenses.toMutableList()
        }

    private fun desconto(pedido: OrderSales, vararg linhas: Int, calcula: Boolean = true) =
        CarregamentoService.descontoDaNota(pedido, nota(pedido, *linhas), calcula)

    private fun igual(esperado: String, valor: BigDecimal?) = assertEquals(0, BigDecimal(esperado).compareTo(valor), "esperado $esperado, veio $valor")

    private fun linha0(fechada: Boolean = false, desonerado: Double = 78.01, ordem: Int = 5) = linha(0, 400.05, desonerado, 161.02, fechada, ordem)
    private fun linha1(ordem: Int = 5) = linha(1, 302.19, 58.93, 121.63, ordem = ordem)

    @Test
    fun `pedido comum manda zero`() {
        igual("0", desconto(pedido(linha0(), linha1()), 0, 1))
        igual("0", desconto(pedido(linha0(), linha1(), percentual = 0.0, desconto = "0.0"), 0, calcula = false))
    }

    @Test
    fun `segunda ordem de carregamento nao copia o desconto que o SAP pos no pedido`() {
        igual("0", desconto(pedido(linha0(fechada = true, desonerado = 0.0), linha1(), percentual = 11.1087, desconto = "78.01"), 1))
        igual("0", desconto(pedido(linha0(fechada = true, desonerado = 0.0), linha1(), percentual = 10.6536, desconto = "78.01", frete = 30.0), 1))
    }

    @Test
    fun `linha que reabriu com o desonerado zerado tambem manda zero, e a estimativa e a do negociado`() {
        val p = pedido(linha0(desonerado = 0.0), linha1(), percentual = 11.1087, desconto = "78.01", total = "565.30")
        val n = nota(p, 0)
        n.discountPercent = CarregamentoService.descontoDaNota(p, n, true)!!.toDouble()
        assertEquals(0.0, n.discountPercent)
        assertEquals(BigDecimal("322.04"), CarregamentoService.totalNotaParaPix(p, n))
    }

    @Test
    fun `desonerado que sai como desconto vai para a nota, inteiro ou por linha`() {
        // codigo de imposto que nao abate: 200 com negociado de 160 e 100 com negociado de 90
        val p = pedido(linha(0, 200.0, null, 80.0), linha(1, 100.0, null, 45.0), percentual = 16.6667, desconto = "50.00")
        igual("16.666667", desconto(p, 0, 1))
        igual("20", desconto(p, 0))
        igual("10", desconto(p, 1))
    }

    @Test
    fun `desonerado como desconto conta o frete na base`() {
        val p = pedido(linha(0, 997.13, null, 462.67), percentual = 6.6341, desconto = "71.79", frete = 85.0)
        igual("6.634138", desconto(p, 0))
    }

    @Test
    fun `sem preco negociado vale o desconto do pedido, com 6 casas`() {
        val p = pedido(linha(0, 600.0, 100.0, null), linha(1, 300.0, 50.0, null), percentual = 3.3333, desconto = "30.00")
        igual("3.333333", desconto(p, 0, 1))
        igual("3.333333", desconto(p, 1))
        igual("3.3333", desconto(pedido(linha(0, 600.0, null, 0.0), percentual = 3.3333), 0))
    }

    @Test
    fun `filial que nao calcula desonerado usa o desconto do pedido mesmo com preco negociado`() {
        igual("5", desconto(pedido(linha(0, 200.0, null, 100.0), percentual = 5.0, desconto = "10.00"), 0, calcula = false))
    }

    @Test
    fun `pedido misto aplica o desconto do pedido so na parte sem preco negociado`() {
        // 1.000 negociado (desonerado abatido) e 1.000 sem negociado, pedido com 10%
        val p = pedido(linha(0, 1000.0, 180.0, 410.0), linha(1, 1000.0, null, null), percentual = 10.0, desconto = "200.00")
        igual("10", desconto(p, 0, 1))
        igual("0", desconto(p, 0))
        igual("10", desconto(p, 1))
    }

    @Test
    fun `sem como saber o desconto certo nao devolve valor`() {
        val fechada = linha(0, 600.0, 0.0, null, fechada = true)
        assertNull(desconto(pedido(fechada, linha(1, 300.0, 50.0, null), percentual = 11.0, desconto = "99.00"), 1))
        assertNull(desconto(pedido(fechada, linha(1, 300.0, null, null), percentual = 11.0, desconto = "99.00"), 1))
        // sem desonerado na linha fechada nada foi trocado
        igual("11", desconto(pedido(linha(0, 600.0, null, null, fechada = true), linha(1, 300.0, null, null), percentual = 11.0, desconto = "99.00"), 1))
    }

    @Test
    fun `nota do pedido inteiro leva o desconto dele com o sinal e os centavos, e bate com o PIX pago`() {
        // formato do 149911: residuo de -0,02 no desconto, total e PIX de 13.650,01
        fun p() = pedido(linha(0, 16955.27, 3305.28, 6825.0), percentual = -0.0001, desconto = "-0.02", total = "13650.01")
        val n = gerar(p(), pix(10, "13650.01")).first.single()
        igual("-0.000118", BigDecimal.valueOf(n.discountPercent!!))
        assertEquals(listOf("13650.01"), n.downPaymentsToDraw!!.map { it.grossAmountToDraw.toString() })
        val desconto = BigDecimal("16955.27").multiply(BigDecimal.valueOf(n.discountPercent!!)).movePointLeft(2).setScale(2, java.math.RoundingMode.HALF_UP)
        igual("13650.01", BigDecimal("16955.27") - desconto - BigDecimal("3305.28"))
        // formato do 131975: 0,75 no pedido e 0,77 pela conta do negociado
        igual("0.001432", desconto(pedido(linha(0, 47890.0, 11310.85, 18289.19), percentual = 0.0012, desconto = "0.75", frete = 4477.15), 0))
    }

    @Test
    fun `residuo de centavos nao vai para a nota parcial`() {
        igual("0", desconto(pedido(linha0(), linha1(), percentual = -0.0028, desconto = "-0.02"), 0))
    }

    @Test
    fun `imposto tipo 28 vem marcado e zerado e nao e linha reaberta`() {
        // formato do 123810: 8.088,36 + 900,00 de frete - 582,36 = 8.406,00
        val p = pedido(linha(0, 8088.36, 0.0, 3753.0, tipo = 28), percentual = 6.479, desconto = "582.36", frete = 900.0)
        igual("6.479046", desconto(p, 0))
        val duas = pedido(linha(0, 200.0, 0.0, 80.0, tipo = 28), linha(1, 100.0, 0.0, 45.0, tipo = 28), percentual = 16.6667, desconto = "50.00")
        val n = nota(duas, 0).also { it.discountPercent = CarregamentoService.descontoDaNota(duas, it, true)!!.toDouble() }
        assertEquals(20.0, n.discountPercent)
        assertEquals(BigDecimal("160.00"), CarregamentoService.totalNotaParaPix(duas, n))
    }

    @Test
    fun `desconto maior que a diferenca para o negociado e do pedido, na nota inteira e na parcial`() {
        // formato do 122725: total 1.260,00, abaixo do negociado
        igual("19.500134", desconto(pedido(linha(0, 1565.22, null, 697.8), percentual = 19.5001, desconto = "305.22"), 0))
        val p = pedido(linha(0, 1000.0, null, 450.0), linha(1, 565.22, null, 250.0), percentual = 19.5001, desconto = "305.22")
        igual("19.500134", desconto(p, 0))
        igual("19.500134", desconto(p, 1))
    }

    /** Gera a nota da ordem 5 pelo endpoint. */
    private fun gerar(p: OrderSales, vararg pix: PixPagoDoPedido): Pair<List<Document>, Any?> {
        val servico = mock<CarregamentoService> {
            on { getById("5") } doReturn OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto"))
            on { planoDeGeracao(5) } doReturn PlanoDeGeracao(p.DocumentLines.filter { it.U_ORD_CARREGAMENTO == 5 }.map { 7 to it.LineNum!! }.toSet(), listOf(), listOf())
            on { procuraSequenceCode(any()) } doReturn listOf(SequenceCode(1))
            on { pixPagosPorPedido(any()) } doReturn (if (pix.isEmpty()) emptyMap() else mapOf(7 to pix.toList()))
        }
        val notas = mock<InvoiceService> { on { getAll(eq(Document::class.java), any<Filter>()) } doReturn listOf() }
        val entregas = mock<DeliveryService> { on { getAll(eq(Document::class.java), any<Filter>()) } doReturn listOf() }
        val pedidos = mock<OrdersService> { on { getAll(eq(OrderSales::class.java), any<Filter>()) } doReturn listOf(p) }
        val lote = argumentCaptor<BatchList>()
        val batch = mock<BatchService> { on { run(any<BatchList>()) } doReturn listOf() }
        val c = CarregamentoController(servico, mock(), notas, entregas, pedidos, batch, mock(), mock(), mock(), mock(), mock(), true)
        c.travaCarregamento = travaLocal()
        c.desonerado = mock<CalculoDesoneradoPedido> { on { calculaNaFilial(any()) } doReturn true }
        val resposta = runCatching { c.saveForAngular(5, listOf(), null) }.getOrNull()
        if (mockingDetails(batch).invocations.isEmpty()) return emptyList<Document>() to resposta?.body
        verify(batch, atLeastOnce()).run(lote.capture())
        return lote.firstValue.filter { it.method == BatchMethod.POST }.map { it.payload as Document } to resposta?.body
    }

    private fun json(n: Document) = JacksonMappers.kotlin().writeValueAsString(n)

    private fun pix(id: Int, saldo: String) = PixPagoDoPedido(id, id + 1000, BigDecimal(saldo))

    @Test
    fun `o endpoint manda o desconto zero no corpo da nota`() {
        val corpo = json(gerar(pedido(linha0(), linha1(), total = "565.30")).first.single())
        assertTrue(corpo.contains("\"DiscountPercent\":0.0"), corpo)
    }

    @Test
    fun `segunda ordem com PIX pago abate o total da nota sem o desconto do pedido`() {
        val p = pedido(linha0(fechada = true, desonerado = 0.0, ordem = 4), linha1(), percentual = 11.1087, desconto = "78.01", total = "565.30")
        val n = gerar(p, pix(10, "1000.00")).first.single()
        assertEquals(listOf(1), n.DocumentLines.map { it.BaseLine })
        assertEquals(0.0, n.discountPercent)
        assertEquals(listOf("243.26"), n.downPaymentsToDraw!!.map { it.grossAmountToDraw.toString() })
    }

    @Test
    fun `desconto do pedido com um e com varios PIX e o mesmo na nota e no abatimento`() {
        fun p() = pedido(linha(0, 600.0, 100.0, null), linha(1, 300.0, 50.0, null, ordem = 6), percentual = 3.3333, desconto = "30.00", total = "720.00")
        listOf(listOf(pix(10, "1000.00")) to listOf("480.00"), listOf(pix(10, "100.00"), pix(11, "1000.00")) to listOf("100.00", "380.00")).forEach { (pagos, abatido) ->
            val n = gerar(p(), *pagos.toTypedArray()).first.single()
            assertEquals(3.333333, n.discountPercent)
            assertEquals(abatido, n.downPaymentsToDraw!!.map { it.grossAmountToDraw.toString() })
        }
    }

    @Test
    fun `sem como saber o desconto certo o endpoint nao gera nota e diz qual pedido`() {
        val p = pedido(linha(0, 600.0, 0.0, null, fechada = true, ordem = 4), linha(1, 300.0, 50.0, null), percentual = 11.0, desconto = "99.00")
        val (notas, recusa) = gerar(p)
        assertTrue(notas.isEmpty())
        assertTrue(recusa.toString().contains("Pedido 97 já tem linha faturada"), recusa.toString())
    }

    @Test
    fun `nota cancelada e refeita nao abate do PIX os centavos que o pedido guardava`() {
        // pedido 149911: o residuo de 0,02 esta no DocTotal, mas a linha reabriu com o imposto zerado e a nota sai com desconto 0
        val p = pedido(linha(0, 16851.84, 0.0, 6824.995), desconto = "3201.83", total = "13650.01")
        val n = nota(p, 0).also { it.discountPercent = CarregamentoService.descontoDaNota(p, it, true)!!.toDouble() }
        assertEquals(0.0, n.discountPercent)
        assertEquals(BigDecimal("13649.99"), CarregamentoService.totalNotaParaPix(p, n))
    }
}
