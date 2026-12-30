package br.andrew.sap.services.documents

import br.andrew.sap.services.logistica.PlanoDeGeracao
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.controllers.logistica.CarregamentoController
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.sistema.SequenceCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.LinhaPedido
import br.andrew.sap.services.logistica.NotaPedido
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import java.time.Duration

/** O SAP recusa nota de pedido que ainda espera o calculo do ICMS desonerado (erro 89): o portal calcula antes de faturar. */
class CalculoDesoneradoPedidoTest {
    private val desonerado = mock<DesoneradoService>()
    private val pedidos = mock<OrdersService>()
    private val odbc = mock<OdbcClient>()
    private val calculo = CalculoDesoneradoPedido(desonerado, pedidos, ImpostosDesonerados(listOf(10), listOf(), listOf(2, 11)), odbc)

    private fun pedido(marca: String, filial: String = "11") = OrderSales("C1", "2026-12-28", listOf(Product("I", "1", "1").also {
        it.DocEntry = 7; it.LineNum = 0; it.LineStatus = "bost_Open"; it.U_ORD_CARREGAMENTO = 5 }), filial).also {
        it.DocEntry = "7"; it.docEntry = 7; it.docNum = "97"; it.docObjectCode = DocumentTypes.oOrders; it.u_pedido_update = marca
        it.DocumentStatus = DocumentStatus.bost_Open
    }

    private fun respostaSap(pedido: OrderSales) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido)))

    private fun noSap(vararg marcas: String) {
        val respostas = marcas.map { respostaSap(pedido(it)) }.toMutableList()
        fun proxima() = if (respostas.size > 1) respostas.removeAt(0) else respostas.single()
        doAnswer { proxima() }.whenever(pedidos).getById(7)
        doAnswer { proxima() to "e1" }.whenever(pedidos).getByIdComEtag(eq(7), anyOrNull())
        doReturn(true).whenever(pedidos).updateIfMatch(any(), any(), anyOrNull())
    }

    /** O documento 7 como esta no SAP agora, que e o que o calculo usa. */
    private fun <S : br.andrew.sap.services.abstracts.EntitiesService<*>> S.com(documento: OrderSales) = also {
        doReturn(respostaSap(documento) to "e1").whenever(it).getByIdComEtag(eq(7), anyOrNull())
        doReturn(true).whenever(it).updateIfMatch(any(), any(), anyOrNull())
    }

    @Test
    fun `so pedido marcado e de filial que calcula esta pendente`() =
        assertEquals(listOf(true, false, false), listOf(pedido("1"), pedido("0"), pedido("1", "5")).map(calculo::pendente))

    @Test
    fun `calcula o pendente uma vez, e nao mexe no que o job ja calculou`() {
        doAnswer { it.getArgument<Document>(0) }.whenever(desonerado).aplicaDesonerado(any(), any())
        noSap("0")
        calculo.garantir(7)
        verify(pedidos, never()).updateIfMatch(any(), any(), anyOrNull())
        noSap("1")
        calculo.garantir(7)
        verify(pedidos, times(1)).updateIfMatch(any(), eq("7"), eq("e1"))
    }

    @Test
    fun `pedido marcado que fechou antes da releitura nao e recalculado`() {
        val fechado = pedido("1").also { it.DocumentStatus = DocumentStatus.bost_Close }
        pedidos.com(fechado)

        calculo.garantir(7)

        verify(pedidos, never()).updateIfMatch(any(), any(), anyOrNull())
    }

    @Test
    fun `gravacao recusada porque o job calculou no meio serve, e se continuar pendente falha`() {
        doAnswer { throw RuntimeException("registro alterado") }.whenever(desonerado).aplicaDesonerado(any(), any())
        noSap("1", "0")
        calculo.garantir(7)
        noSap("1")
        assertThrows<RuntimeException> { calculo.garantir(7) }
    }

    @Test
    fun `grava o pedido como esta no SAP agora, e nao a copia da lista`() {
        val enviado = argumentCaptor<Any>()
        doAnswer { it.getArgument<Document>(0) }.whenever(desonerado).aplicaDesonerado(any(), any())
        // depois da leitura da lista tiraram o pedido da ordem 5 e mudaram a quantidade
        pedidos.com(pedido("1").also { p -> p.DocumentLines.single().let { it.U_ORD_CARREGAMENTO = null; it.Quantity = "3" } })

        assertTrue(calculo.calcular(pedido("1")))

        verify(pedidos).updateIfMatch(enviado.capture(), eq("7"), eq("e1"))
        (enviado.firstValue as Document).DocumentLines.single().let { assertEquals(null to "3", it.U_ORD_CARREGAMENTO to it.Quantity) }
    }

    @Test
    fun `pedido que muda entre a leitura e a gravacao fica para a proxima, e antes de faturar pede para tentar de novo`() {
        doAnswer { it.getArgument<Document>(0) }.whenever(desonerado).aplicaDesonerado(any(), any())
        noSap("1")
        doReturn(false).whenever(pedidos).updateIfMatch(any(), any(), anyOrNull())
        assertEquals(false, calculo.calcular(pedido("1")))
        assertThrows<IllegalStateException> { calculo.garantir(7) }
        // quem mudou foi o proprio job, que calculou
        noSap("1", "0")
        doReturn(false).whenever(pedidos).updateIfMatch(any(), any(), anyOrNull())
        calculo.garantir(7)
    }

    private fun comDesconto() = pedido("1").also { it.discountPercent = 2.5 }

    /** Resposta de pedido-total-negociado.sql: 100 unidades em 1 linha, folga de 0,05 + 0,01 + 0,02. */
    private fun totais(total: String, esperado: String = "1000", negociadas: Int = 1) {
        whenever(odbc.consultar(any(), eq(mapOf("pedido" to 7)), any())).thenReturn(QueryResponse(rows = listOf(mapOf(
            "Esperado" to esperado, "Total" to total, "Tolerancia" to "0.08", "LinhasNegociadas" to negociadas))))
    }

    @Test
    fun `desconto no cabecalho com o total negociado so tira a marca, ate o limite da folga`() {
        pedidos.com(comDesconto())
        listOf("999.92", "1000", "1000.08").forEach { total ->
            totais(total)
            calculo.calcular(comDesconto())
        }
        // so a marca: as observacoes do pedido nao vao no corpo
        verify(pedidos, times(3)).updateIfMatch(eq(mapOf("U_pedido_update" to "0")), eq("7"), eq("e1"))
        verifyNoInteractions(desonerado)
    }

    @Test
    fun `desconto no cabecalho fora do negociado, ou sem com o que comparar, nao grava nada`() {
        pedidos.com(comDesconto())
        fun recusa() = assertThrows<DescontoNoCabecalhoException> { calculo.calcular(comDesconto()) }.message!!
        listOf("999.91", "1000.09").forEach { totais(it); recusa() }
        totais("1000", negociadas = 0)
        recusa()
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse())
        assertEquals("O Pedido 97 tem desconto no cabeçalho e o ICMS desonerado não pode ser calculado assim. " +
            "Remova o desconto do cabeçalho ou coloque-o no preço negociado.", recusa())
        verify(pedidos, never()).updateIfMatch(any(), any(), anyOrNull())
        verifyNoInteractions(desonerado)
    }

    @Test
    fun `desconto que o SAP nao deixa gravar tambem pede para mudar o desconto, e outra falha passa como veio`() {
        totais("1000")
        pedidos.com(comDesconto())
        fun sapRecusa(corpo: String) = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "", HttpHeaders(), corpo.toByteArray(), Charsets.UTF_8)
            .also { doAnswer { _ -> throw it }.whenever(pedidos).updateIfMatch(any(), any(), anyOrNull()) }
        fun corpo(motivo: String) = """{"error":{"code":-1116,"message":{"lang":"pt-br","value":"$motivo"}}}"""
        listOf("(7) Desconto não permitido", "(7) Não permitido desconto divergente do valor do impoto desonerado",
            "(7) O desconto deve ser informado na linha", "(88) O total do documento diverge do valor negociado. Esperado 1, encontrado 2").forEach { motivo ->
            val causa = sapRecusa(corpo(motivo))
            val recusa = assertThrows<DescontoNoCabecalhoException> { calculo.calcular(comDesconto()) }
            assertEquals(causa, recusa.cause)
            assertTrue(recusa.paraLog.endsWith("Recusa do SAP: $motivo"), recusa.paraLog)
            assertTrue(motivo !in recusa.message!!)
        }
        listOf(corpo("(666) O item esta bloqueado"), corpo("O campo de Desconto na linha está com valor negativo!"), "", "<html>").forEach {
            val causa = sapRecusa(it)
            assertEquals(causa, assertThrows<CalculoRecusadoException> { calculo.calcular(comDesconto()) }.cause)
        }
        whenever(odbc.consultar(any(), any(), any())).thenThrow(IllegalStateException("sap-odbc fora"))
        assertEquals("sap-odbc fora", assertThrows<IllegalStateException> { calculo.calcular(comDesconto()) }.message)
    }

    @Test
    fun `cotacao e rascunho seguem a mesma regra, cada um nas suas tabelas e no seu servico`() {
        val servico = mock<QuotationsService>()
        for ((origem, tabelas) in mapOf(OrigemDesonerado.COTACAO to listOf("OQUT", "QUT1", "QUT3"), OrigemDesonerado.RASCUNHO to listOf("ODRF", "DRF1", "DRF3"))) {
            servico.com(comDesconto())
            totais("900")
            val recusa = assertThrows<DescontoNoCabecalhoException> { calculo.calcular(comDesconto(), origem, servico) }.message!!
            assertTrue(recusa.startsWith("${origem.rotulo} 97 tem desconto no cabeçalho"), recusa)
            verify(servico, never()).updateIfMatch(any(), any(), anyOrNull())

            totais("1000")
            calculo.calcular(comDesconto(), origem, servico)
            verify(servico).updateIfMatch(eq(mapOf("U_pedido_update" to "0")), eq("7"), eq("e1"))
            val sql = argumentCaptor<String>()
            verify(odbc, org.mockito.kotlin.atLeastOnce()).consultar(sql.capture(), any(), any())
            assertEquals(tabelas.toSet() + "OUSG", Regex("(?:FROM|JOIN) \"(\\w+)\"").findAll(sql.lastValue).map { it.groupValues[1] }.toSet())
            org.mockito.Mockito.clearInvocations(servico)
        }
        doAnswer { it.getArgument<Document>(0) }.whenever(desonerado).aplicaDesonerado(any(), any())
        servico.com(pedido("1"))
        calculo.calcular(pedido("1"), OrigemDesonerado.COTACAO, servico)
        verify(desonerado).aplicaDesonerado(any(), eq(false))
        calculo.calcular(pedido("1"), OrigemDesonerado.RASCUNHO, servico)
        verify(desonerado).aplicaDesonerado(any(), eq(true))
        verifyNoInteractions(pedidos)
    }

    @Test
    fun `consulta do total negociado usa a conta e a folga do erro 88`() {
        val sql = SqlResource.carregar("odbc/pedido-total-negociado.sql").replace(Regex("\\s+"), " ")
        assertEquals(setOf("pedido"), Regex(""":(\w+)""").findAll(sql).map { it.groupValues[1] }.toSet())
        listOf("""0.05 + 0.0001 * SUM(COALESCE(linha."Quantity", 0)) + 0.02 * COUNT(1) AS "Tolerancia"""",
            """THEN ROUND(linha."U_preco_negociado" * linha."Quantity", 2) ELSE ROUND(COALESCE(linha."LineTotal", 0), 2)""",
            """COALESCE(cab."TotalExpns", 0) - COALESCE(frete."FreteLancado", 0) + COALESCE(frete."FreteEsperado", 0)""",
            """WHEN COALESCE(d."U_frete_negociado", 0) > 0 THEN d."U_frete_negociado" ELSE COALESCE(d."LineTotal", 0)""",
            """ROUND(MAX(cab."DocTotal"), 2) AS "Total"""", """COALESCE(usg."FreeChrgBP", 'N') = 'N'""", """d."ExpnsCode" = 1""")
            .forEach { assertTrue(it in sql, it) }
    }

    private val batch = mock<BatchService>()
    private fun gerar(desonerado: CalculoDesoneradoPedido,
                      plano: PlanoDeGeracao = PlanoDeGeracao(setOf(7 to 0), emptyList(), emptyList()),
                      status: String = "Aberto"): Pair<Int, String> {
        val servico = mock<CarregamentoService>()
        val inv = mock<InvoiceService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        val ent = mock<DeliveryService>().also { whenever(it.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf()) }
        whenever(servico.getById("5")).thenReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to status)))
        whenever(servico.planoDeGeracao(5)).thenReturn(plano)
        whenever(servico.procuraSequenceCode(any())).thenReturn(listOf(SequenceCode(1)))
        val c = CarregamentoController(servico, mock(), inv, ent, pedidos, batch, mock(), mock(), mock(), mock(), mock(), true)
        c.desonerado = desonerado
        c.travaCarregamento = travaLocal()
        return c.saveForAngular(5, listOf(), null).let { it.statusCode.value() to it.body.toString() }
    }

    @Test
    fun `ordem cancelada antes da primeira nota para antes de ler pedidos ou calcular ICMS`() {
        val icms = mock<CalculoDesoneradoPedido>()
        val (status, corpo) = gerar(icms, status = "Cancelado")

        assertEquals(400, status)
        assertTrue("Cancelado" in corpo)
        verifyNoInteractions(pedidos, icms, batch)
    }

    @Test
    fun `ordem em faturamento em outra instancia impede alteracao ou cancelamento do status`() {
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val template = mock<StringRedisTemplate>()
        val values = mock<ValueOperations<String, String>>()
        whenever(redis.ifAvailable).thenReturn(template)
        whenever(template.opsForValue()).thenReturn(values)
        whenever(values.setIfAbsent(eq("carregamento:5"), any<String>(), any<Duration>())).thenReturn(true, false, false)
        val servico = mock<CarregamentoService>()
        val c = CarregamentoController(servico, mock(), mock(), mock(), pedidos, batch, mock(), mock(), mock(), mock(), mock(), true)
        c.travaCarregamento = TravaContratoVendaFutura(redis)
        val usuario = User("1", "", UserOriginEnum.EmployeesInfo, "", bussinesPlace = emptyList())

        TravaContratoVendaFutura(redis).executarCarregamento(5) {
            assertThrows<ContratoOcupadoException> { c.atualizarStatus("5", mapOf("U_Status" to "Cancelado"), usuario) }
            assertThrows<ContratoOcupadoException> { c.cancel("5", usuario) }
        }
        verifyNoInteractions(servico, batch)
    }

    @Test
    fun `a ordem calcula o pedido pendente, le o preco novo e fatura`() {
        whenever(pedidos.getAll(eq(OrderSales::class.java), any<Filter>())).thenReturn(listOf(pedido("1")),
            listOf(pedido("0").also { it.DocumentLines.single().UnitPrice = "120" }))
        val pronto = mock<CalculoDesoneradoPedido>().also { doReturn(true).whenever(it).pendente(any()) }
        var preco: String? = null
        doAnswer { preco = (it.getArgument<BatchList>(0).first().payload as Document).DocumentLines.single().UnitPrice; listOf<Any>() }
            .whenever(batch).run(any<BatchList>())
        assertEquals(200, gerar(pronto).first)
        verify(pronto).garantir(7)
        assertEquals("120", preco)
    }

    @Test
    fun `pedido fechado ja coberto nao entra na leitura para calcular ou gerar a nota`() {
        val plano = CarregamentoService.planoDeGeracao(5,
            listOf(LinhaPedido(7, 0, 1.0), LinhaPedido(8, 0, 1.0, LineStatus = "C", DocStatus = "C")),
            listOf(NotaPedido(91, 8, 0, 1.0, 5)))
        val filtros = argumentCaptor<Filter>()
        whenever(pedidos.getAll(eq(OrderSales::class.java), filtros.capture())).thenReturn(listOf(pedido("1")), listOf(pedido("0")))
        val calculo = mock<CalculoDesoneradoPedido>().also { whenever(it.pendente(any())).thenReturn(true) }
        val lote = argumentCaptor<BatchList>()
        whenever(batch.run(lote.capture())).thenReturn(emptyList())

        assertEquals(200, gerar(calculo, plano).first)
        assertEquals(listOf(listOf(7), listOf(7)), filtros.allValues.map { it.propertie.single().value })
        verify(calculo).garantir(7)
        verify(calculo, never()).garantir(8)
        assertEquals(7, (lote.firstValue.single().payload as Document).DocumentLines.single().BaseEntry)
    }

    @Test
    fun `pedido que fechou depois do plano nao gera nota a partir de linha ainda marcada aberta`() {
        val fechado = pedido("1").also { it.DocumentStatus = DocumentStatus.bost_Close }
        whenever(pedidos.getAll(eq(OrderSales::class.java), any<Filter>())).thenReturn(listOf(fechado))

        assertEquals(400 to "{mensagem=${CarregamentoService.ORDEM_MUDOU}}", gerar(calculo))
        verify(pedidos, never()).getById(7)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `pedido com desconto no cabecalho diz o que fazer em vez de mandar esperar`() {
        whenever(pedidos.getAll(eq(OrderSales::class.java), any<Filter>())).thenReturn(listOf(comDesconto()))
        pedidos.com(comDesconto())
        whenever(pedidos.getById(7)).thenReturn(respostaSap(comDesconto()))
        totais("900")

        val (status, corpo) = gerar(calculo)

        assertEquals(400, status)
        assertTrue("Pedido 97 tem desconto no cabeçalho" in corpo && "preço negociado. Nenhuma nota foi gerada." in corpo, corpo)
        assertTrue("aguarde" !in corpo, corpo)
        verify(pedidos, never()).updateIfMatch(any(), any(), anyOrNull())
        verify(batch, never()).run(any<BatchList>())
    }

    /** Fatura a ordem 5 com o SAP recusando a gravacao do calculo por [motivo]. */
    private fun gerarRecusado(motivo: String, frete: Boolean = false, faturado: Boolean = false, odbcFora: Boolean = false): Pair<Int, String> {
        val p = pedido("1")
        // JSON do SAP: status e impostos da linha sao so de leitura, e o pedido escrito por nos sai sem eles.
        val doSap = JacksonMappers.plain().readValue("""{"DocEntry":7,"DocNum":97,"CardCode":"C1","DocumentStatus":"bost_Open","Cancelled":"tNO",
            "BPL_IDAssignedToInvoice":"11","U_pedido_update":"1","DocumentLines":[{"ItemCode":"I","LineNum":0,"DocEntry":7,"Quantity":1,"LineStatus":"bost_Open"}${
            if (faturado) """,{"ItemCode":"J","LineNum":1,"DocEntry":7,"Quantity":1,"LineStatus":"bost_Close",
            "LineTaxJurisdictions":[{"TaxAmount":78.01,"Unencumbered":"tYES","JurisdictionType":25}]}""" else ""}]}""", OData::class.java)
        doAnswer { it.getArgument<Document>(0) }.whenever(desonerado).aplicaDesonerado(any(), any())
        whenever(pedidos.getAll(eq(OrderSales::class.java), any<Filter>())).thenReturn(listOf(p))
        doReturn(doSap to "e1").whenever(pedidos).getByIdComEtag(eq(7), anyOrNull())
        doReturn(doSap).whenever(pedidos).getById(7)
        val corpo = """{"error":{"code":-1116,"message":{"lang":"pt-br","value":"$motivo"}}}"""
        doAnswer { throw HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "", HttpHeaders(), corpo.toByteArray(), Charsets.UTF_8) }
            .whenever(pedidos).updateIfMatch(any(), any(), anyOrNull())
        whenever(odbc.consultar(any(), any(), any())).thenAnswer {
            if (odbcFora) throw IllegalStateException("sap-odbc fora")
            val sql = it.getArgument<String>(0)
            QueryResponse(rows = when {
                "TargetType" in sql && faturado -> listOf(mapOf("DocEntry" to "7", "LineNum" to "1"))
                "Desonerado" in sql && frete -> listOf(mapOf("Pedido" to "7", "Linha" to "0", "Desonerado" to "42.22"))
                else -> emptyList()
            })
        }
        return gerar(calculo).also { verify(batch, never()).run(any<BatchList>()) }
    }

    @Test
    fun `calculo recusado pelo SAP diz o motivo e o que fazer, sem mandar esperar`() {
        val erro88 = "(88) O total do documento diverge do valor negociado. Esperado 1414.37, encontrado 372.15 (tolerancia 0.09)"
        val inicio = "{mensagem=O SAP recusou o cálculo do ICMS desonerado do Pedido 97: "
        val valores = "(valor negociado R$ 1.414,37, total do pedido R$ 372,15)"
        assertEquals(400 to inicio + "o frete tem ICMS desonerado e está sem valor negociado $valores. Preencha o frete negociado no pedido e tente novamente. " +
            "Nenhuma nota foi gerada.}", gerarRecusado(erro88, frete = true))
        val outro88 = 400 to inicio + "o total é diferente do valor negociado $valores. Corrija os preços ou o frete do pedido e tente novamente. Nenhuma nota foi gerada.}"
        assertEquals(outro88, gerarRecusado(erro88))
        assertEquals(outro88, gerarRecusado(erro88, frete = true, faturado = true, odbcFora = true))
        assertEquals(400 to inicio + "ele já tem produto faturado e não pode mais ser recalculado $valores. " +
            "Feche o pedido no SAP e faça um pedido novo com o que falta faturar. Nenhuma nota foi gerada.}", gerarRecusado(erro88, frete = true, faturado = true))
        // Motivo que nao e do total nem do desconto: um pedido novo cairia na mesma recusa, e o SAP e que sabe dizer por que.
        val vencido = "(17) Não é permitido realizar venda para cliente com titulo vencido"
        listOf(false, true).forEach { faturado ->
            assertEquals(400 to inicio + "$vencido. Resolva o motivo e tente novamente; se não conseguir, procure a Tecnologia. Nenhuma nota foi gerada.}",
                gerarRecusado("$vencido.", faturado = faturado))
        }
        assertEquals(400 to inicio + "ele já tem produto faturado e não pode mais ser recalculado. Feche o pedido no SAP e faça um pedido novo com o que falta faturar. " +
            "Nenhuma nota foi gerada.}", gerarRecusado("Desconto não permitido", faturado = true))
    }

    @Test
    fun `gravacao ao mesmo tempo por outro usuario continua pedindo para esperar`() {
        val (status, corpo) = gerarRecusado("Internal error (-2039) occurred")
        assertEquals(409, status)
        assertTrue("aguarde alguns segundos" in corpo, corpo)
    }

    @Test
    fun `sem conseguir calcular, ou recusada pelo SAP, responde 409 com a mensagem`() {
        whenever(pedidos.getAll(eq(OrderSales::class.java), any<Filter>())).thenReturn(listOf(pedido("1")))
        val falha = mock<CalculoDesoneradoPedido>().also {
            doReturn(true).whenever(it).pendente(any()); doAnswer { throw RuntimeException("SAP fora") }.whenever(it).garantir(7) }
        gerar(falha).let { (status, corpo) ->
            assertEquals(409, status)
            assertTrue("Pedido 97 ainda está calculando" in corpo && "Nenhuma nota foi gerada" in corpo && "Se continuar, procure a Tecnologia." in corpo, corpo)
        }
        verify(batch, never()).run(any<BatchList>())

        val texto = "Pedido 97: 400 - (89) O pedido ainda está calculando o ICMS desonerado; aguarde alguns segundos e tente de novo."
        doAnswer { throw BatchRecusadoException(texto) }.whenever(batch).run(any<BatchList>())
        gerar(mock()).let { (status, corpo) -> assertEquals(409, status); assertTrue(texto in corpo, corpo) }
    }
}
