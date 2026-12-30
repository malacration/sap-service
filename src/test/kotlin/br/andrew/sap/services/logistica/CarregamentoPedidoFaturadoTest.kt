package br.andrew.sap.services.logistica

import br.andrew.sap.controllers.logistica.CarregamentoController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.logistica.Carregamento
import br.andrew.sap.model.logistica.CarregamentoDto
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DeliveryService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.spy
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.mockito.kotlin.verify

/** Pedido com produto faturado que o SAP recusa alterar: a recusa vem antes da primeira gravacao, com uma mensagem clara. */
class CarregamentoPedidoFaturadoTest {

    private val comDestino = setOf(7 to 0)

    /** Linha 0 faturada e linha 1 aberta; o pedido 8 esta todo aberto. */
    private fun dados(id: Int, tipo: Int = 25, contrato: Int? = null, fechada: Boolean = id == 7, filial: Int = 2) = """
        {"DocEntry":$id,"DocNum":${id + 90},"CardCode":"C1","DocumentStatus":"bost_Open","Cancelled":"tNO","BPL_IDAssignedToInvoice":"$filial","U_venda_futura":$contrato,"DocumentLines":[
          {"ItemCode":"A","LineNum":0,"DocEntry":$id,"Quantity":2,"LineStatus":"${if (fechada) "bost_Close" else "bost_Open"}",
           "LineTaxJurisdictions":[{"TaxAmount":78.01,"Unencumbered":"tYES","JurisdictionType":$tipo}]},
          {"ItemCode":"B","LineNum":1,"DocEntry":$id,"Quantity":2,"LineStatus":"bost_Open","U_ORD_CARREGAMENTO":${if (id == 8) 5 else null}}]}"""

    private fun pedido(id: Int, tipo: Int = 25, contrato: Int? = null, fechada: Boolean = id == 7, filial: Int = 2) =
        JacksonMappers.plain().readValue(dados(id, tipo, contrato, fechada, filial), OData::class.java).tryGetValue<OrderSales>()

    private fun servico(batch: BatchService = mock(), pedidos: OrdersService = mock()) =
        CarregamentoService(batch, pedidos, mock(), mock(), mock(), mock(), mock(), mock(), CarregamentoUtilizacoes(listOf(9)))
            .also { it.impostos = ImpostosDesonerados(listOf(10), listOf(28), listOf(2, 4, 11, 17, 18)) }

    private fun travados(vararg p: OrderSales, destino: Set<Pair<Int, Int>> = comDestino) = servico().faturadosEmParte(p.toList(), destino).map { it.DocEntry }

    @Test
    fun `so o pedido comum com linha faturada, outra aberta e desonerado, em filial que calcula`() {
        assertEquals(listOf("7"), travados(pedido(7), pedido(8)))
        assertEquals(listOf<String?>(), travados(pedido(7, contrato = 22)))
        assertEquals(listOf<String?>(), travados(pedido(7, tipo = 28)))
        assertEquals(listOf<String?>(), travados(pedido(7, fechada = false)))
        assertEquals(listOf<String?>(), travados(pedido(7, filial = 6)))
        // linha fechada na mao, sem documento de destino
        assertEquals(listOf<String?>(), travados(pedido(7), destino = emptySet()))
        // tudo faturado
        assertEquals(listOf<String?>(), travados(pedido(7).also { p -> p.DocumentLines.forEach { it.LineStatus = "bost_Close" } }))
    }

    private class Cena(val controller: CarregamentoController, val servico: CarregamentoService, val batch: BatchService)

    /** O pedido 8 ja esta na ordem 5; [faturado8] = a linha 0 dele foi faturada fora da ordem. */
    private fun cena(faturado8: Boolean = false): Cena {
        val servico = mock<CarregamentoService> {
            on { getById("5") } doReturn OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto"))
            on { save(any()) } doReturn OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto"))
            on { linhasComDestino(any()) } doReturn (if (faturado8) comDestino + (8 to 0) else comDestino)
            on { docEntryPedido(5) } doReturn listOf(DocEntry(8))
            on { faturadosEmParte(any(), any()) } doAnswer { servico().faturadosEmParte(it.getArgument(0), it.getArgument(1)) }
        }
        val pedidos = mock<OrdersService> {
            on { getById("7") } doReturn JacksonMappers.plain().readValue(dados(7), OData::class.java)
            on { getById("8") } doReturn JacksonMappers.plain().readValue(dados(8, fechada = faturado8), OData::class.java)
        }
        val notas = mock<InvoiceService> { on { getAll(eq(Document::class.java), any<Filter>()) } doReturn listOf() }
        val entregas = mock<DeliveryService> { on { getAll(eq(Document::class.java), any<Filter>()) } doReturn listOf() }
        val batch = mock<BatchService> { on { run(any<BatchList>()) } doReturn listOf() }
        val c = CarregamentoController(servico, mock(), notas, entregas, pedidos, batch, mock(), mock(), mock(), mock(), mock(), true)
        c.travaCarregamento = travaLocal()
        return Cena(c, servico, batch)
    }

    private fun dto(ordem: Int?, vararg pedidos: Int) = CarregamentoDto(Carregamento(ordem, "x", "Aberto", U_filial = 2, U_placa = "ABC1D23",
        U_motorista = null, U_capacidadeCaminhao = null, U_transportadora = null), pedidos.toList(), listOf(), null)

    private fun nadaGravado(cena: Cena) {
        verify(cena.servico, never()).save(any())
        verify(cena.servico, never()).update(any(), any())
        verify(cena.batch, never()).run(any<BatchList>())
    }

    private fun mensagem(r: org.springframework.http.ResponseEntity<Any>): Any? {
        assertEquals(400, r.statusCode.value())
        return (r.body as Map<*, *>)["mensagem"]
    }

    @Test
    fun `criar e editar recusam antes de gravar qualquer coisa`() {
        listOf(null, 5).forEach { ordem ->
            val cena = cena()
            assertEquals("O Pedido 97 já tem produto faturado e o SAP não permite mais colocá-lo em uma ordem de carregamento. Nada foi gravado. " +
                "Retire este pedido da ordem e fature o restante diretamente no SAP, conferindo o frete já cobrado.",
                mensagem(cena.controller.save(dto(ordem, 7, 8), null)))
            nadaGravado(cena)
        }
    }

    @Test
    fun `mais de um pedido sai na mesma mensagem`() {
        val texto = mensagem(cena(faturado8 = true).controller.save(dto(null, 7, 8), null)).toString()
        assertTrue(texto.startsWith("Os Pedidos 97, 98 já têm"), texto)
    }

    @Test
    fun `pedido mandado duas vezes pela tela e citado e gravado uma vez so`() {
        val recusado = cena()
        whenever(recusado.servico.emOutraOrdemAtiva(any(), anyOrNull(), any())).thenAnswer { c -> c.getArgument<List<OrderSales>>(0).map { it to 12 } }
        assertEquals("O Pedido 98 já está na ordem de carregamento 12. Nada foi gravado. " +
            "Atualize a busca de pedidos ou retire o pedido da outra ordem antes de incluir nesta.", mensagem(recusado.controller.save(dto(null, 8, 8), null)))
        nadaGravado(recusado)
        assertTrue(mensagem(cena().controller.save(dto(null, 7, 7), null)).toString().startsWith("O Pedido 97 já tem"))

        val aceito = cena()
        assertEquals(200, aceito.controller.save(dto(null, 8, 8), null).statusCode.value())
        val lote = org.mockito.kotlin.argumentCaptor<BatchList>()
        verify(aceito.batch).run(lote.capture())
        assertEquals(1, lote.firstValue.size)
    }

    @Test
    fun `retirar o pedido da ordem tambem recusa, com a mensagem propria`() {
        val cena = cena(faturado8 = true)
        val texto = mensagem(cena.controller.save(dto(5), null)).toString()
        assertTrue(texto.startsWith("O SAP não permite mais retirar da ordem o Pedido 98"), texto)
        assertTrue(texto.endsWith("Mantenha o pedido na ordem e gere a nota por aqui; se não conseguir, ou se a mercadoria não for sair, procure a Tecnologia."), texto)
        nadaGravado(cena)
    }

    @Test
    fun `editar a ordem mantendo o pedido faturado nela continua valendo`() {
        val cena = cena(faturado8 = true)
        assertEquals(200, cena.controller.save(dto(5, 8), null).statusCode.value())
        verify(cena.batch, never()).run(any<BatchList>())
    }

    @Test
    fun `sem pedido faturado em parte a ordem e gravada`() {
        val cena = cena()
        assertEquals(200, cena.controller.save(dto(null, 8), null).statusCode.value())
        verify(cena.batch).run(any<BatchList>())
    }

    @Test
    fun `vincular um pedido so, fora da tela, tem as mesmas recusas`() {
        val pedidos = mock<OrdersService> { on { getById(7) } doReturn JacksonMappers.plain().readValue(dados(7), OData::class.java) }
        val servico = mock<CarregamentoService> { on { linhasComDestino(any()) } doReturn emptySet() }
        val c = br.andrew.sap.controllers.documents.OrderSalesController(pedidos, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(),
            mock(), mock(), mock(), servico, false, false)
        whenever(servico.emOutraOrdemAtiva(any(), anyOrNull(), any())).thenAnswer { listOf(it.getArgument<List<OrderSales>>(0).single() to 4) }
        assertTrue(assertThrows<br.andrew.sap.services.comercial.SituacaoRecusadaException> { c.devolver(7, 5) }.message!!.contains("já está na ordem de carregamento 4"))
        whenever(servico.emOutraOrdemAtiva(any(), anyOrNull(), any())).thenReturn(emptyList())
        whenever(servico.faturadosEmParte(any(), any())).thenAnswer { it.getArgument<List<OrderSales>>(0) }
        assertTrue(assertThrows<br.andrew.sap.services.comercial.SituacaoRecusadaException> { c.devolver(7, 5) }.message!!.contains("já tem produto faturado"))
        verify(pedidos, never()).update(any(), any())
        whenever(servico.faturadosEmParte(any(), any())).thenReturn(emptyList())
        c.devolver(7, 5)
        verify(pedidos).update(any(), eq("7"))
    }

    /** [ordemDo7] = a ordem da linha aberta do pedido 7. */
    private fun cancelar(batch: BatchService, destino: Set<Pair<Int, Int>>, ordemDo7: Int? = 5): CarregamentoService {
        val pedidos = mock<OrdersService> {
            listOf(7, 8).forEach { id -> on { getById(id.toString()) } doReturn JacksonMappers.plain().readValue(
                if (id == 7) dados(7).replace("\"U_ORD_CARREGAMENTO\":null", "\"U_ORD_CARREGAMENTO\":$ordemDo7") else dados(id), OData::class.java) }
        }
        val s = spy(servico(batch, pedidos))
        doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")) to "e").`when`(s).getByIdComEtag(5)
        doReturn(listOf(DocEntry(8), DocEntry(7))).`when`(s).docEntryPedido(5)
        doReturn(destino).`when`(s).linhasComDestino(any())
        doReturn(true).`when`(s).updateIfMatch(any(), any(), anyOrNull())
        return s
    }

    @Test
    fun `cancelar recusa antes de liberar qualquer pedido`() {
        val batch = mock<BatchService>()
        val s = cancelar(batch, comDestino)
        val e = assertThrows<CancelamentoRecusadoException> { s.cancelar("5", "u", listOf()) }
        assertEquals("A ordem 5 não pode ser cancelada pelo portal: o Pedido 97 teve produto faturado fora dela e o SAP não permite mais alterá-lo. " +
            "Nada foi alterado. Use \"Importar notas e entregas do SAP\" e gere as notas que faltam; se a mercadoria não for sair, procure a Tecnologia e informe o número da ordem e do pedido.", e.message)
        verify(batch, never()).run(any<BatchList>())
        verify(s, never()).updateIfMatch(any(), any(), anyOrNull())
    }

    @Test
    fun `pedido faturado sem linha a liberar nao impede o cancelamento`() {
        val batch = mock<BatchService>()
        // a linha aberta do pedido 7 tambem tem destino: o cancelamento nao altera esse pedido
        assertEquals("Cancelado", cancelar(batch, comDestino + (7 to 1)).cancelar("5", "u", listOf()).U_Status)
        verify(batch).run(any<BatchList>())
        // so a linha faturada do pedido 7 era da ordem: a aberta esta livre ou em outra ordem
        listOf(null, 12).forEach { ordem ->
            val lote = mock<BatchService>()
            assertEquals("Cancelado", cancelar(lote, comDestino, ordem).cancelar("5", "u", listOf()).U_Status)
            assertEquals(listOf(1), linhasLiberadas(lote)) // a do pedido 8
        }
    }

    /** Service com o sap-odbc respondendo que so [ativas] seguram pedidos. */
    private fun comOrdens(odbc: br.andrew.sap.services.odbc.OdbcClient, vararg ativas: Int): CarregamentoService {
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { c ->
            val pedidas = c.getArgument<Map<String, Any?>>(1)["ordens"] as List<*>
            br.andrew.sap.services.odbc.QueryResponse(rows = ativas.filter { it in pedidas }.map { mapOf("DocEntry" to "$it") })
        }
        return CarregamentoService(mock(), mock(), mock(), odbc, mock(), mock(), mock(), mock(), CarregamentoUtilizacoes(listOf(9)))
    }

    /** Pedido 8 com as linhas 0 e 1 nas ordens dadas. */
    private fun nasOrdens(linha0: Int?, linha1: Int?, contrato: Int? = null, faturada0: Boolean = false) = pedido(8, contrato = contrato, fechada = faturada0)
        .also { it.DocumentLines[0].U_ORD_CARREGAMENTO = linha0; it.DocumentLines[1].U_ORD_CARREGAMENTO = linha1 }

    @Test
    fun `so segura o pedido com linha a vincular presa em outra ordem ativa`() {
        val s = comOrdens(mock(), 12, 13)
        fun ordens(p: OrderSales, ordem: Int? = 5, destino: Set<Pair<Int, Int>> = emptySet()) = s.emOutraOrdemAtiva(listOf(p), ordem, destino).map { it.second }

        assertEquals(listOf(12), ordens(nasOrdens(12, 12)))
        assertEquals(listOf(12), ordens(nasOrdens(12, null), ordem = null))
        assertEquals(listOf(12, 13), ordens(nasOrdens(12, 13)))
        // livre, ja nesta ordem, ou presa a uma ordem fechada, cancelada, que falhou ou que nao existe
        listOf(nasOrdens(null, null), nasOrdens(5, 5), nasOrdens(6, 6), nasOrdens(0, 0)).forEach { assertEquals(listOf<Int>(), ordens(it)) }
        // dividido: a outra ordem ja faturou a linha dela (ou parte), e o resto vai em uma nova. Vale para venda futura
        listOf(null, 22).forEach { contrato ->
            assertEquals(listOf<Int>(), ordens(nasOrdens(12, null, contrato, faturada0 = true), destino = setOf(8 to 0)))
            assertEquals(listOf<Int>(), ordens(nasOrdens(12, null, contrato), destino = setOf(8 to 0)))
        }
    }

    @Test
    fun `sem vinculo com outra ordem nao consulta nada`() {
        val odbc = mock<br.andrew.sap.services.odbc.OdbcClient>()
        val s = CarregamentoService(mock(), mock(), mock(), odbc, mock(), mock(), mock(), mock(), CarregamentoUtilizacoes(listOf(9)))
        assertTrue(s.emOutraOrdemAtiva(listOf(nasOrdens(null, null), nasOrdens(5, 5)), 5, emptySet()).isEmpty())
        verifyNoInteractions(odbc)
    }

    @Test
    fun `criar e editar recusam pedido de outra ordem antes de gravar, dizendo qual`() {
        listOf(null, 6).forEach { ordem ->
            val cena = cena()
            whenever(cena.servico.getById("6")).thenReturn(OData(linkedMapOf("DocEntry" to 6, "U_Status" to "Aberto")))
            whenever(cena.servico.emOutraOrdemAtiva(any(), anyOrNull(), any())).thenAnswer { c -> c.getArgument<List<OrderSales>>(0).map { it to 12 } }
            assertEquals("O Pedido 98 já está na ordem de carregamento 12. Nada foi gravado. " +
                "Atualize a busca de pedidos ou retire o pedido da outra ordem antes de incluir nesta.", mensagem(cena.controller.save(dto(ordem, 8), null)))
            nadaGravado(cena)
        }
    }

    @Test
    fun `duas ordens salvas ao mesmo tempo com o mesmo pedido, so uma grava`() {
        val cena = cena()
        cena.controller.travaCarregamento.executarVinculoPedidos(listOf(8)) {
            assertThrows<br.andrew.sap.services.comercial.ContratoOcupadoException> { cena.controller.save(dto(null, 8), null) }
        }
        nadaGravado(cena)
        assertEquals(200, cena.controller.save(dto(null, 8), null).statusCode.value())
    }

    /** Pedido 8 dividido: a linha 0 e da ordem 12 e a linha 1 da ordem 5. */
    private fun dividido() = JacksonMappers.plain().readValue(dados(8).replaceFirst("\"LineNum\":0,", "\"LineNum\":0,\"U_ORD_CARREGAMENTO\":12,"), OData::class.java)

    private fun linhasLiberadas(batch: BatchService): List<Int> {
        val lote = org.mockito.kotlin.argumentCaptor<BatchList>()
        verify(batch).run(lote.capture())
        return Regex("\"LineNum\":(\\d+)").findAll(JacksonMappers.kotlin().writeValueAsString(lote.firstValue.map { it.payload })).map { it.groupValues[1].toInt() }.toList()
    }

    @Test
    fun `retirar o pedido da ordem, ou cancelar, nao solta a linha que esta em outra ordem`() {
        val cena = cena()
        whenever(cena.controller.pedidoVendaService.getById("8")).thenReturn(dividido())
        assertEquals(200, cena.controller.save(dto(5), null).statusCode.value())
        assertEquals(listOf(1), linhasLiberadas(cena.batch))

        val batch = mock<BatchService>()
        val pedidos = mock<OrdersService> { on { getById("8") } doReturn dividido() }
        val s = spy(servico(batch, pedidos))
        doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")) to "e").`when`(s).getByIdComEtag(5)
        doReturn(listOf(DocEntry(8))).`when`(s).docEntryPedido(5)
        doReturn(emptySet<Pair<Int, Int>>()).`when`(s).linhasComDestino(any())
        doReturn(true).`when`(s).updateIfMatch(any(), any(), anyOrNull())
        s.cancelar("5", "u", listOf())
        assertEquals(listOf(1), linhasLiberadas(batch))
    }
}
