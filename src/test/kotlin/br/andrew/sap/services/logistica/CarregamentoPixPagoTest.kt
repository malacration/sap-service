package br.andrew.sap.services.logistica

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.AdditionalExpenses
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

/** A nota da ordem consome o saldo dos PIX do pedido ate o total da nota. */
class CarregamentoPixPagoTest {

    private val odbc: OdbcClient = mock(OdbcClient::class.java)
    private val service = CarregamentoService(
        mock(br.andrew.sap.services.batch.BatchService::class.java),
        mock(br.andrew.sap.services.documents.OrdersService::class.java),
        mock(br.andrew.sap.services.abstracts.SqlQueriesService::class.java),
        odbc,
        mock(br.andrew.sap.services.fiscal.TaxNfeService::class.java),
        mock(br.andrew.sap.model.sistema.SapEnvrioment::class.java),
        mock(org.springframework.web.client.RestTemplate::class.java),
        mock(br.andrew.sap.services.security.AuthService::class.java),
        CarregamentoUtilizacoes(listOf(9)),
    )

    private fun linha(pedido: Int, docEntry: Int, saldo: String) =
        mapOf("Pedido" to pedido, "DocEntry" to docEntry, "DocNum" to docEntry + 100, "Saldo" to saldo)

    @Test
    fun `agrupa os PIX por pedido mantendo a ordem da consulta`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            linha(80533, 6450, "3240.000000"),
            linha(80533, 6460, "100.5"),
            linha(80421, 6470, "50"),
        )))

        val pix = service.pixPagosPorPedido(listOf(80533, 80421, 80473))

        assertEquals(setOf(80533, 80421), pix.keys)
        assertEquals(listOf(6450, 6460), pix[80533]!!.map { it.docEntry })
        assertEquals(listOf(6550, 6560), pix[80533]!!.map { it.docNum })
        assertEquals(0, BigDecimal("3240").compareTo(pix[80533]!![0].saldo))
        assertEquals(0, BigDecimal("100.5").compareTo(pix[80533]!![1].saldo))
        assertEquals(null, pix[80473])
    }

    @Test
    fun `uma consulta so para todos os pedidos da ordem`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse())

        service.pixPagosPorPedido(listOf(1, 2, 3))

        val params = argumentCaptor<Map<String, Any?>>()
        org.mockito.kotlin.verify(odbc, org.mockito.kotlin.times(1)).consultar(any(), params.capture(), any())
        assertEquals(mapOf("pedidos" to listOf(1, 2, 3)), params.firstValue)
    }

    @Test
    fun `ordem sem pedidos nao consulta o banco`() {
        assertTrue(service.pixPagosPorPedido(emptyList()).isEmpty())
        verifyNoInteractions(odbc)
    }

    @Test
    fun `abatimento vai para o SAP com DocEntry e valor bruto`() {
        val pix = PixPagoDoPedido(6450, 6450, BigDecimal("3240.00"))
        val abatimento = CarregamentoService.abatimentosDoPix(listOf(pix), BigDecimal("3320.00")).single()
        val json = JacksonMappers.plain().writeValueAsString(abatimento)

        assertTrue(json.contains("\"DocEntry\":6450"), json)
        assertTrue(json.contains("\"GrossAmountToDraw\":3240.00"), json)
    }

    @Test
    fun `um PIX maior que a nota abate somente o total dela`() {
        val pix = listOf(PixPagoDoPedido(6450, 6600, BigDecimal("6757.73")))

        val abatimento = CarregamentoService.abatimentosDoPix(pix, BigDecimal("3790.02")).single()

        assertEquals(6450, abatimento.docEntry)
        assertEquals(BigDecimal("3790.02"), abatimento.grossAmountToDraw)
    }

    @Test
    fun `dois PIX abatem primeiro o mais antigo e completam com o segundo`() {
        val pix = listOf(PixPagoDoPedido(6455, 6600, BigDecimal("50.009")), PixPagoDoPedido(6450, 6601, BigDecimal("60")))

        val abatimentos = CarregamentoService.abatimentosDoPix(pix, BigDecimal("95.23"))

        assertEquals(listOf(6455, 6450), abatimentos.map { it.docEntry })
        assertEquals(listOf(BigDecimal("50.00"), BigDecimal("45.23")), abatimentos.map { it.grossAmountToDraw })
    }

    @Test
    fun `pedido inteiro usa o DocTotal do SAP e para quando o PIX cobre exatamente o total`() {
        val linha = Product("A", "1", "30.00")
        val pedido = OrderSales("C1", null, listOf(linha)).also { it.DocTotal = "25.97" }
        val nota = OrderSales("C1", null, listOf(linha))
        val pix = listOf(PixPagoDoPedido(6450, 6600, BigDecimal("25.97")), PixPagoDoPedido(6451, 6601, BigDecimal("50.00")))

        val total = requireNotNull(CarregamentoService.totalNotaParaPix(pedido, nota))
        val abatimento = CarregamentoService.abatimentosDoPix(pix, total).single()

        assertEquals(6450, abatimento.docEntry)
        assertEquals(BigDecimal("25.97"), abatimento.grossAmountToDraw)
    }

    @Test
    fun `nota parcial inclui frete desconto proporcional e so imposto desonerado das linhas faturadas`() {
        val linha = JacksonMappers.plain().readValue("""
            {"ItemCode":"A","Quantity":1,"UnitPrice":100.12345,"LineTotal":100.10,
             "LineTaxJurisdictions":[{"TaxAmount":15.12,"Unencumbered":"tYES"},{"TaxAmount":4.00,"Unencumbered":"tNO"}]}
        """.trimIndent(), DocumentLines::class.java)
        val outraLinha = Product("B", "1", "200.20")
        val frete = AdditionalExpenses.frete(30.00)
        val pedido = OrderSales("C1", null, listOf(linha, outraLinha)).also {
            it.DocTotal = "282.15"
            it.totalDiscount = "33.03"
            it.documentAdditionalExpenses.add(frete)
        }
        val nota = OrderSales("C1", null, listOf(linha)).also { it.documentAdditionalExpenses.add(frete) }
        nota.discountPercent = CarregamentoService.descontoDaNota(pedido, nota, false)!!.toDouble()
        val pix = listOf(PixPagoDoPedido(6450, 6600, BigDecimal("250.00")))

        val total = requireNotNull(CarregamentoService.totalNotaParaPix(pedido, nota))
        val abatimento = CarregamentoService.abatimentosDoPix(pix, total).single()

        assertEquals(BigDecimal("101.97"), abatimento.grossAmountToDraw)
    }

    @Test
    fun `nota sem valor a pagar nao envia abatimentos de valor zero`() {
        val pix = listOf(PixPagoDoPedido(6450, 6600, BigDecimal("50.00")))

        assertTrue(CarregamentoService.abatimentosDoPix(pix, BigDecimal.ZERO).isEmpty())
    }

    private val textoTrava = "Pedido com PIX pago: a nota tem que usar o adiantamento 6450, " +
        "no total de R$ 3240,00 (o menor entre o saldo dos PIX do pedido e o total da nota)."
    private val trava = "Pedido %s: 400 - (7) $textoTrava"
    private val gerarDeNovo = " Nenhuma nota foi gerada: gere as notas novamente. Se a recusa se repetir, procure o financeiro."
    private val pixDoPedido = mapOf(80473 to listOf(PixPagoDoPedido(14894, 6450, BigDecimal("3240"))))
    private val descricoes = mapOf(80421 to "Pedido 80421", 80473 to "Pedido 80473", 80533 to "Pedido 80533")

    @Test
    fun `le o DocNum e o total em reais da SBO_SP_VALIDACAO_FINANCEIRA`() {
        val exigido = 6450 to BigDecimal("3240.00")

        assertEquals(exigido, CarregamentoService.valorExigidoPeloPix(textoTrava))
        assertEquals(exigido, CarregamentoService.valorExigidoPeloPix("(7) $textoTrava"))
        assertEquals(null, CarregamentoService.valorExigidoPeloPix("(89) $textoTrava"))
        assertEquals(null, CarregamentoService.valorExigidoPeloPix(textoTrava.replace("3240,00", "3240.00")))
        assertEquals(null, CarregamentoService.valorExigidoPeloPix("Pedido com PIX pago: a nota tem que usar o adiantamento 6450 no valor total do saldo (R$ 3240,00)."))
    }

    private val textoAntigo = "Pedido com PIX pago: use o adiantamento 6450 (saldo disponível R$ 12,34) até zerar a nota ou o adiantamento. " +
        "Valor ainda a receber: R$ 0,03."

    @Test
    fun `le o que falta receber na trava antiga, sem confundir com o total da nova`() {
        val falta = 6450 to BigDecimal("0.03")

        assertEquals(falta, CarregamentoService.faltaReceberComPix(textoAntigo))
        assertEquals(falta, CarregamentoService.faltaReceberComPix("(7) $textoAntigo"))
        assertEquals(null, CarregamentoService.valorExigidoPeloPix(textoAntigo))
        assertEquals(null, CarregamentoService.faltaReceberComPix(textoTrava))
        assertEquals(null, CarregamentoService.faltaReceberComPix("(89) $textoAntigo"))
        assertEquals(null, CarregamentoService.faltaReceberComPix(textoAntigo.replace("0,03", "0.03")))
    }

    @Test
    fun `erro da trava antiga tambem cita o pedido dono e manda gerar de novo`() {
        assertEquals("Pedido 80473: 400 - (7) $textoAntigo" + gerarDeNovo,
            CarregamentoService.comPedidoDoPix("Pedido 80533: 400 - (7) $textoAntigo", pixDoPedido, descricoes))
    }

    @Test
    fun `erro da trava passa a citar o pedido dono do adiantamento`() {
        val corrigido = CarregamentoService.comPedidoDoPix(trava.format(80533), pixDoPedido, descricoes)

        assertEquals(trava.format(80473) + gerarDeNovo, corrigido)
    }

    @Test
    fun `adiantamento sem dono conhecido perde o prefixo que nao e confiavel`() {
        val corrigido = CarregamentoService.comPedidoDoPix(trava.format(80533), emptyMap(), descricoes)

        assertEquals(trava.format(80533).removePrefix("Pedido 80533: ") + gerarDeNovo, corrigido)
    }

    @Test
    fun `outro erro do SAP volta como veio`() {
        val outro = "Pedido 80533: 400 - Lote insuficiente"

        assertEquals(outro, CarregamentoService.comPedidoDoPix(outro, pixDoPedido, descricoes))
    }

    @Test
    fun `a consulta segue os criterios da trava de PIX pago`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/carregamento-pix-pago.sql"))

        listOf(
            "\"U_TX_DocTypeRef\" = 17", "\"U_TX_DocEntryRef\" IN (:pedidos)", "\"CANCELED\" = 'N'",
            "\"DocStatus\" = 'C'", "NOT EXISTS", "\"BaseType\" = 203", "\"Saldo\" > 0.01",
            // o abatido liquido do SAP: a INV9 sozinha prendia o que uma devolucao ja devolveu
            "\"DocTotal\" - IFNULL(dpi.\"DpmAppl\", 0)", "ORDER BY A.\"Pedido\", A.\"DocNum\"",
        ).forEach { assertTrue(sql.contains(it), "faltou: $it") }
    }
}
