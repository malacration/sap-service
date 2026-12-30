package br.andrew.sap.services.logistica

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.logistica.Carregamento
import br.andrew.sap.model.logistica.CarregamentoLinha
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.fiscal.TaxNfeService
import br.andrew.sap.model.producao.BatchStock
import br.andrew.sap.model.sap.BatchesGroupByItemCode
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.security.AuthService
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.web.client.RestTemplate
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.services.odbc.SqlResource
import tools.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource

class CarregamentoVinculoNotasTest {

    private fun nota(doc: Int, pedido: Int, linha: Int, qtd: Double, ordem: Int? = 0) = NotaPedido(doc, pedido, linha, qtd, ordem)
    private fun linha(pedido: Int, n: Int, qtd: Double) = LinhaPedido(pedido, n, qtd)
    //Consultas da ordem de carregamento: as de leitura da ordem moraram em views/ (SQLQueries) e hoje estao em odbc/ (sap-odbc).
    private fun view(nome: String) =
        if (ClassPathResource("odbc/$nome").exists()) br.andrew.sap.services.odbc.SqlResource.carregar("odbc/$nome")
        else ClassPathResource("views/carregamento/$nome").inputStream.bufferedReader().readText()
    private val mapper = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()

    private val etagLido = "W/\"1\""

    private fun vincular(ordem: Int, linhas: List<LinhaPedido>, notas: List<NotaPedido>, reserva: Int = 0,
                         atual: (Int) -> Int = { 0 }, gravadas: MutableList<Int> = mutableListOf(),
                         aceita: (Int, String?) -> Boolean = { _, _ -> true }) =
        CarregamentoService.vincularNotas(ordem, linhas, notas, reserva, { LeituraNota(atual(it), etagLido) }) { nota, etag ->
            aceita(nota, etag).also { ok -> if (ok) gravadas += nota }
        }

    // F1
    @Test
    fun `NF parcial nao conta o pedido como faturado, NF completa conta`() {
        val linhas = listOf(linha(10, 0, 100.0), linha(10, 1, 50.0), linha(11, 0, 20.0))
        val parcial = vincular(7, linhas, listOf(nota(500, 10, 0, 40.0), nota(500, 10, 1, 50.0), nota(501, 11, 0, 20.0)))
        assertEquals(listOf(10), parcial.pedidosSemNota)
        assertFalse(parcial.todosFaturados)

        val completo = vincular(7, linhas, listOf(nota(500, 10, 0, 40.0), nota(502, 10, 0, 60.0), nota(500, 10, 1, 50.0), nota(501, 11, 0, 20.0)))
        assertTrue(completo.pedidosSemNota.isEmpty())
        assertTrue(completo.todosFaturados)
    }

    @Test
    fun `a view casa linha da NF com linha do pedido desta ordem e a conta so considera as linhas da ordem`() {
        val sql = view("notas-pedidos-ordem.sql")
        assertTrue(sql.contains("r.\"LineNum\" = l.\"BaseLine\""))
        assertTrue(sql.contains("r.\"U_ORD_CARREGAMENTO\" = :U_ORD_CARREGAMENTO"))
        assertTrue(view("linhas-pedidos-ordem.sql").contains("\"U_ORD_CARREGAMENTO\" = :U_ORD_CARREGAMENTO"))
        // Linha de outro carregamento nao esta em `linhas`: uma NF que cobre so ela nao fatura nada desta ordem.
        assertEquals(listOf(10), vincular(7, listOf(linha(10, 0, 5.0)), emptyList()).pedidosSemNota)
    }

    @Test
    fun `NF de outra ordem nao conta como faturado`() {
        val r = vincular(7, listOf(linha(10, 0, 5.0)), listOf(nota(500, 10, 0, 5.0, ordem = 99)))
        assertEquals(listOf(500), r.conflitos)
        assertEquals(listOf(10), r.pedidosSemNota)
    }

    private fun retirada(fatura: Int, linha: Int, qtd: Double) = CarregamentoLinha(U_docEntryFatura = fatura, U_baseLine = linha, U_qtdRetirada = qtd)
    private fun entrega(fatura: Int, linha: Int, qtd: Double) = EntregaRetirada(900, fatura, linha, qtd)

    @Test
    fun `retirada so esta cumprida quando a entrega cobre a quantidade de cada linha`() {
        val linhas = listOf(linha(10, 0, 5.0))
        val notas = listOf(nota(500, 10, 0, 5.0))
        val retiradas = listOf(retirada(60, 0, 10.0), retirada(61, 2, 4.0))

        // Sem entrega: as duas pendentes e todosFaturados falso.
        assertEquals(2, CarregamentoService.retiradasPendentes(retiradas, emptyList()))
        assertFalse(vincular(7, linhas, notas, reserva = 2).todosFaturados)
        // Existir UMA entrega nao basta: so a fatura 60 foi entregue, a 61 continua pendente.
        assertEquals(1, CarregamentoService.retiradasPendentes(retiradas, listOf(entrega(60, 0, 10.0))))
        // Entrega parcial (6 de 10) deixa a retirada pendente; duas entregas somam.
        assertEquals(1, CarregamentoService.retiradasPendentes(retiradas, listOf(entrega(60, 0, 6.0), entrega(61, 2, 4.0))))
        assertEquals(1, CarregamentoService.retiradasPendentes(retiradas, listOf(entrega(60, 0, 6.0), entrega(60, 0, 4.0), entrega(61, 3, 4.0))))
        // Todas cobertas: nada pendente e todosFaturados verdadeiro.
        assertEquals(0, CarregamentoService.retiradasPendentes(retiradas, listOf(entrega(60, 0, 10.0), entrega(61, 2, 4.0))))
        assertTrue(vincular(7, linhas, notas, reserva = 0).todosFaturados)
        assertEquals(0, CarregamentoService.retiradasPendentes(emptyList(), emptyList()))
        // A view conta so entrega ativa (CANCELED = 'N') desta ordem, baseada em fatura (BaseType 13) linha a linha.
        val sql = view("entregas-retiradas-ordem.sql")
        listOf("l.\"BaseType\" = 13", "d.\"CANCELED\" = 'N'", "d.\"U_faturadoOrdemCarregamento\" = :U_ORD_CARREGAMENTO", "l.\"BaseLine\" AS \"FaturaLinha\"")
            .forEach { assertTrue(sql.contains(it), it) }
    }

    private fun servicoComSpy(sql: SqlQueriesService = mock(SqlQueriesService::class.java), batch: BatchService = mock(BatchService::class.java),
                              pedidos: OrdersService = mock(OrdersService::class.java), odbc: OdbcClient = mock(OdbcClient::class.java)) =
        spy(CarregamentoService(batch, pedidos, sql, odbc, mock(TaxNfeService::class.java), mock(SapEnvrioment::class.java),
            mock(RestTemplate::class.java), mock(AuthService::class.java), CarregamentoUtilizacoes(listOf(9))))

    private fun vazio() = mapper.readValue<OData>("""{"value":[]}""")

    // R5 + S2: cancelar na ordem original (solta os pedidos, depois status), status condicional ao ETag
    @Test
    fun `cancelar solta os pedidos e so depois grava so os campos do cancelamento, condicional ao ETag lido`() {
        val sql = mock(SqlQueriesService::class.java)
        whenever(sql.execute(any<String>(), any<List<Parameter>>())).thenReturn(vazio())
        val servico = servicoComSpy(sql)
        doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto", "U_custoFrete" to 99.0)) to "W/\"7\"").whenever(servico).getByIdComEtag(5)
        doReturn(true).whenever(servico).updateIfMatch(any(), any(), anyOrNull())

        val devolvido = servico.cancelar("5", "Maria", listOf())

        val enviado = argumentCaptor<Any>()
        verify(servico).updateIfMatch(enviado.capture(), eq("5"), eq("W/\"7\""))
        assertEquals(mapOf("U_Status" to "Cancelado", "U_usuario" to "Maria", "U_acao" to "Cancelada"), enviado.firstValue)
        assertFalse(mapper.writeValueAsString(enviado.firstValue).contains("U_custoFrete"))
        // Sem marcadores nem reversao: nenhum outro PATCH.
        verify(servico, org.mockito.Mockito.never()).update(any(), any())
        assertEquals("Cancelado", devolvido.U_Status)
        assertTrue(mapper.writeValueAsString(mapper.readValue<Carregamento>("""{"DocEntry":5,"U_custoFrete":null}""")).contains("\"U_custoFrete\":null"))
    }

    @Test
    fun `cancelar recusa ordem fechada ou cancelada e ordem com nota ou entrega ligada, sem gravar nada`() {
        val batch = mock(BatchService::class.java)
        val sql = mock(SqlQueriesService::class.java)
        whenever(sql.execute(any<String>(), any<List<Parameter>>())).thenReturn(vazio())
        val servico = servicoComSpy(sql, batch)
        fun status(valor: String?) = doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to valor)) to "e").whenever(servico).getByIdComEtag(5)
        val emitida = br.andrew.sap.model.sap.documents.Invoice("C1", null, listOf(), "2").also { it.docEntry = 90; it.docNum = "1090" }

        listOf("Fechado", "Cancelado", null).forEach {
            status(it)
            val erro = assertThrows(CancelamentoRecusadoException::class.java) { servico.cancelar("5", "Maria", listOf()) }
            assertTrue((it ?: "vazio") in erro.message!!, erro.message)
        }
        listOf("Aberto", "Falhou").forEach {
            status(it)
            val erro = assertThrows(CancelamentoRecusadoException::class.java) { servico.cancelar("5", "Maria", listOf(emitida)) }
            assertTrue("1090" in erro.message!!, erro.message)
        }
        verify(servico, org.mockito.Mockito.never()).updateIfMatch(any(), any(), anyOrNull())
        org.mockito.kotlin.verifyNoInteractions(batch, sql)

        doReturn(true).whenever(servico).updateIfMatch(any(), any(), anyOrNull())
        assertEquals("Cancelado", servico.cancelar("5", "Maria", listOf()).U_Status)
    }

    @Test
    fun `cancelar com 412 no PATCH do status pede para recarregar`() {
        val sql = mock(SqlQueriesService::class.java)
        whenever(sql.execute(any<String>(), any<List<Parameter>>())).thenReturn(vazio())
        val servico = servicoComSpy(sql)
        doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")) to "W/\"7\"").whenever(servico).getByIdComEtag(5)
        doReturn(false).whenever(servico).updateIfMatch(any(), any(), anyOrNull())

        val erro = assertThrows(ConflitoDeVersaoException::class.java) { servico.cancelar("5", "Maria", listOf()) }
        assertEquals("A ordem foi alterada por outro usuário, recarregue.", erro.message)
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        assertTrue(fonte.contains("catch (e: ConflitoDeVersaoException)") && fonte.contains("mapOf(\"mensagem\" to e.message)"))
    }

    @Test
    fun `se soltar os pedidos falhar o status nao e gravado e nada e revertido`() {
        val sql = mock(SqlQueriesService::class.java)
        whenever(sql.execute(any<String>(), any<List<Parameter>>())).thenReturn(mapper.readValue<OData>("""{"value":[{"DocEntry":10}]}"""))
        // pedidoVendaService.getById devolve null no mock: a falha aparece ao soltar os pedidos.
        val servico = servicoComSpy(sql)
        doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")) to "W/\"7\"").whenever(servico).getByIdComEtag(5)

        assertThrows(Exception::class.java) { servico.cancelar("5", "Maria", listOf()) }

        verify(servico, org.mockito.Mockito.never()).updateIfMatch(any(), any(), anyOrNull())
        verify(servico, org.mockito.Mockito.never()).update(any(), any())
    }

    @Test
    fun `o codigo nao tem mais marcadores de operacao em andamento nem reserva da ordem`() {
        val controlador = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        val servico = java.io.File("src/main/kotlin/br/andrew/sap/services/logistica/CarregamentoService.kt").readText()
        listOf("ACAO_CANCELANDO", "ACAO_GERANDO_ENTREGAS", "emAndamento", "mensagemEmAndamento").forEach {
            assertFalse(controlador.contains(it) || servico.contains(it), it)
        }
        // Geracao normal de primeira vez: sem reserva previa, le a ordem pelo getById como no original.
        val ini = controlador.indexOf("val lidos = lerPedidos()")
        val normal = controlador.substring(ini, controlador.indexOf("private fun entregasEmLote"))
        assertFalse(normal.contains("updateIfMatch"))
        assertTrue(normal.contains("carregamentoServico.getById(docEntry.toString())"))
    }

    // T2 (simplificado): fechamento do caminho misto condicional ao ETag lido, sem deixar a ordem presa
    @Test
    fun `caminho misto fecha com If-Match do ETag lido no inicio e, se 412, a ordem continua Aberta para a retentativa`() {
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        val ini = fonte.indexOf("private fun gerarEntregasFaltantes")
        val corpo = fonte.substring(ini, fonte.indexOf("private fun fecharPedidos", ini))
        assertTrue(corpo.indexOf("batchService.run") < corpo.indexOf("\"U_Status\" to \"Fechado\""))
        assertTrue(corpo.contains("docEntry.toString(), etagLeitura)"))
        assertTrue(corpo.contains("alterada por outro usuário antes de fechar"))
        assertFalse(corpo.contains("carregamentoServico.update("), "nenhum PATCH incondicional no caminho misto")
        assertTrue(corpo.indexOf("verificar()") < corpo.indexOf("batchService.run"))
        // 412 -> a retentativa cai no ramo "sem pendencia", que so fecha a ordem (T3).
        assertTrue(fonte.contains("getByIdComEtag(docEntry)"))
    }

    // T3
    @Test
    fun `retentativa com notas ja emitidas nunca fecha pedido de venda, so a ordem`() {
        val r = Retentativa(faltantes = emptyList())
        val erro = assertThrows(Exception::class.java) { r.controller.saveForAngular(5, listOf(), null) }
        assertTrue(erro.message!!.contains("ja tem notas geradas"), erro.message)
        val gravado = argumentCaptor<Any>().also { verify(r.ordens).update(it.capture(), eq("5")) }.firstValue as Map<*, *>
        assertEquals("Fechado" to "Fechada (as notas já existiam)", gravado["U_Status"] to gravado["U_acao"])
        org.mockito.kotlin.verifyNoInteractions(r.pedidos, r.lote)
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        // Geracao normal de primeira vez continua fechando os pedidos.
        assertTrue(fonte.contains("pedidosFechaveis(pedidosParaFechar, it.first)"))
    }

    @Test
    fun `segunda rodada nao grava de novo`() {
        val gravadas = mutableListOf<Int>()
        val linhas = listOf(linha(10, 0, 5.0))
        val r1 = vincular(7, linhas, listOf(nota(500, 10, 0, 5.0)), gravadas = gravadas)
        assertEquals(listOf(500), r1.vinculadas)
        assertEquals(listOf(500), gravadas)

        val outra = mutableListOf<Int>()
        val r2 = vincular(7, linhas, listOf(nota(500, 10, 0, 5.0, ordem = 7)), gravadas = outra)
        assertTrue(r2.vinculadas.isEmpty())
        assertEquals(listOf(500), r2.jaVinculadas)
        assertTrue(outra.isEmpty())
    }

    // F3
    @Test
    fun `se outra ordem ligou a NF entre a consulta e o PATCH, vira conflito e nao grava`() {
        val gravadas = mutableListOf<Int>()
        val r = vincular(7, listOf(linha(10, 0, 5.0)), listOf(nota(500, 10, 0, 5.0, ordem = 0)), atual = { 99 }, gravadas = gravadas)
        assertEquals(listOf(500), r.conflitos)
        assertTrue(gravadas.isEmpty() && r.vinculadas.isEmpty())
        assertEquals(listOf(10), r.pedidosSemNota)
        // Reler e achar a propria ordem (corrida com a mesma ordem) tambem nao regrava.
        val mesma = vincular(7, listOf(linha(10, 0, 5.0)), listOf(nota(500, 10, 0, 5.0, ordem = 0)), atual = { 7 }, gravadas = gravadas)
        assertEquals(listOf(500), mesma.jaVinculadas)
        assertTrue(gravadas.isEmpty())
    }

    // R2
    @Test
    fun `o PATCH vai condicionado ao ETag lido e 412 reclassifica pela releitura`() {
        val linhas = listOf(linha(10, 0, 5.0))
        val notas = listOf(nota(500, 10, 0, 5.0))

        val etags = mutableListOf<String?>()
        vincular(7, linhas, notas, aceita = { _, etag -> etags += etag; true })
        assertEquals(listOf(etagLido), etags)

        // 412 e a releitura mostra outra ordem: conflito, nada gravado.
        var leituras = 0
        val gravadas = mutableListOf<Int>()
        val conflito = vincular(7, linhas, notas, gravadas = gravadas, aceita = { _, _ -> false },
            atual = { if (leituras++ == 0) 0 else 99 })
        assertEquals(listOf(500), conflito.conflitos)
        assertTrue(gravadas.isEmpty())

        // 412 e a releitura mostra esta mesma ordem: ja vinculada.
        leituras = 0
        val mesma = vincular(7, linhas, notas, aceita = { _, _ -> false }, atual = { if (leituras++ == 0) 0 else 7 })
        assertEquals(listOf(500), mesma.jaVinculadas)

        // 412 uma vez, releitura ainda livre: grava na segunda tentativa.
        var tentativas = 0
        val depois = vincular(7, linhas, notas, aceita = { _, _ -> ++tentativas > 1 })
        assertEquals(listOf(500), depois.vinculadas)
        assertEquals(2, tentativas)

        // 412 sempre: nao fica em loop.
        assertThrows(IllegalStateException::class.java) { vincular(7, linhas, notas, aceita = { _, _ -> false }) }
    }

    // R3
    @Test
    fun `fechar exige ordem Aberta e cobertura completa, com mensagem das pendencias`() {
        assertNull(CarregamentoService.mensagemDeFechamento("Aberto", emptyList(), 0))
        assertTrue(CarregamentoService.mensagemDeFechamento("Fechado", emptyList(), 0)!!.contains("Fechado"))
        assertTrue(CarregamentoService.mensagemDeFechamento("Cancelado", emptyList(), 0)!!.contains("Aberta"))
        val m = CarregamentoService.mensagemDeFechamento("Aberto", listOf(10, 12), 2)!!
        assertTrue(m.contains("10, 12") && m.contains("2 retirada(s)"), m)
        assertTrue(CarregamentoService.mensagemDeFechamento("Aberto", listOf(10), 0)!!.contains("pedidos sem nota"))
        assertTrue(CarregamentoService.mensagemDeFechamento("Aberto", emptyList(), 1)!!.contains("retirada"))

        val sql = mock(SqlQueriesService::class.java)
        whenever(sql.execute(any<String>(), any<List<Parameter>>())).thenReturn(vazio())
        //Linhas e notas da ordem agora vem do sap-odbc: ordem sem nada.
        val odbc = mock(OdbcClient::class.java)
        whenever(odbc.consultar(any(), any(), any())).thenReturn(br.andrew.sap.services.odbc.QueryResponse())
        val servico = servicoComSpy(sql, odbc = odbc)
        doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Fechado")) to "W/\"3\"").whenever(servico).getByIdComEtag(5)
        // Ordem ja Fechada: recusa sem consultar pedidos nem entregas.
        val fechada = servico.validarFechamento(5)
        assertTrue(fechada.motivo!!.contains("Fechado"))
        org.mockito.Mockito.verifyNoInteractions(sql)
        // Aberta, sem linhas e sem retiradas: pode fechar e devolve o ETag para o PATCH condicional.
        doReturn(OData(linkedMapOf("DocEntry" to 6, "U_Status" to "Aberto")) to "W/\"4\"").whenever(servico).getByIdComEtag(6)
        val aberta = servico.validarFechamento(6)
        assertNull(aberta.motivo)
        assertEquals("W/\"4\"", aberta.etag)
        // O endpoint /status valida antes de gravar Fechado.
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        assertTrue(fonte.contains("payload[\"U_Status\"] == \"Fechado\"") && fonte.contains("validarFechamento(ordem)"))
        // S2: o PATCH do fechamento e condicional ao ETag e 412 vira 400 com a mensagem de recarregar.
        assertTrue(fonte.contains("carregamentoServico.updateIfMatch(payload + mapOf(") && fonte.contains("validacao.etag"))
        assertTrue(fonte.contains("ConflitoDeVersaoException().message"))
    }

    // R4
    @Test
    fun `so falta entregar o que as entregas existentes nao cobrem`() {
        val retiradas = listOf(
            CarregamentoLinha(U_docEntryFatura = 60, U_baseLine = 0, U_qtdRetirada = 10.0, U_itemCode = "PAC1", U_cardCode = "C1"),
            CarregamentoLinha(U_docEntryFatura = 61, U_baseLine = 2, U_qtdRetirada = 4.0, U_itemCode = "PAC2", U_cardCode = "C1"),
            CarregamentoLinha(U_docEntryFatura = 62, U_baseLine = 1, U_qtdRetirada = 3.0, U_itemCode = "PAC3", U_cardCode = "C1"),
        )
        val faltam = CarregamentoService.retiradasFaltantes(retiradas, listOf(entrega(60, 0, 6.0), entrega(61, 2, 4.0)))
        assertEquals(listOf(60 to 0, 62 to 1), faltam.map { it.U_docEntryFatura!! to it.U_baseLine!! })
        // Parcial (6 de 10): falta so a diferenca; sem entrega: falta tudo; item e cliente seguem na linha.
        assertEquals(4.0, faltam[0].U_qtdRetirada!!, 1e-9)
        assertEquals(3.0, faltam[1].U_qtdRetirada!!, 1e-9)
        assertEquals("PAC1", faltam[0].U_itemCode)
        assertEquals(2, CarregamentoService.retiradasPendentes(retiradas, listOf(entrega(60, 0, 6.0), entrega(61, 2, 4.0))))
        assertTrue(CarregamentoService.retiradasFaltantes(retiradas, retiradas.map { entrega(it.U_docEntryFatura!!, it.U_baseLine!!, it.U_qtdRetirada!!) }).isEmpty())

        // Pelo endpoint: so a entrega do que falta vai no lote, e a ordem fecha com o ETag da leitura; pedido nenhum e tocado.
        val falta = faltam.take(1)
        val r = Retentativa(falta)
        val lotes = BatchesGroupByItemCode().also { it.DocEntry = 60; it.BaseType = 13; it.BaseLine = 0; it.ItemCode = "PAC1"
            it.Batches = listOf(BatchStock("L1", "4.0", "500.01")) }
        assertEquals(200, r.controller.saveForAngular(5, listOf(lotes), null).statusCode.value())
        verify(r.ordens).entregasDaOrdem(any(), eq(falta), any())
        val enviado = argumentCaptor<br.andrew.sap.services.batch.BatchList>().also { verify(r.lote).run(it.capture()) }.firstValue
        assertEquals(1, enviado.size)
        val fechou = argumentCaptor<Any>().also { verify(r.ordens).updateIfMatch(it.capture(), eq("5"), eq(etagLido)) }.firstValue as Map<*, *>
        assertEquals("Fechado", fechou["U_Status"])
        org.mockito.kotlin.verifyNoInteractions(r.pedidos)
    }

    /** Ordem 5 aberta, com nota ja emitida e todos os pedidos cobertos: o que [faltantes] diz e a unica pendencia. */
    private inner class Retentativa(faltantes: List<CarregamentoLinha>) {
        val ordens = org.mockito.kotlin.mock<CarregamentoService>()
        val pedidos = org.mockito.kotlin.mock<OrdersService>()
        val lote = org.mockito.kotlin.mock<BatchService>()
        private val notas = org.mockito.kotlin.mock<br.andrew.sap.services.documents.InvoiceService>()
        private val entregas = org.mockito.kotlin.mock<br.andrew.sap.services.documents.DeliveryService>()
        val controller = br.andrew.sap.controllers.logistica.CarregamentoController(ordens, org.mockito.kotlin.mock(), notas, entregas, pedidos, lote,
            org.mockito.kotlin.mock(), org.mockito.kotlin.mock(), org.mockito.kotlin.mock(), org.mockito.kotlin.mock(), org.mockito.kotlin.mock(), true)
            .also { it.travaCarregamento = br.andrew.sap.services.comercial.travaLocal() }

        init {
            val emitida = br.andrew.sap.model.sap.documents.Invoice("C1", null, listOf(), "2").also { it.docEntry = 90; it.docNum = "90" }
            whenever(notas.getAll(eq(br.andrew.sap.model.sap.documents.base.Document::class.java), any<br.andrew.sap.infrastructure.odata.Filter>())).thenReturn(listOf(emitida))
            whenever(entregas.getAll(eq(br.andrew.sap.model.sap.documents.base.Document::class.java), any<br.andrew.sap.infrastructure.odata.Filter>())).thenReturn(listOf())
            whenever(ordens.getByIdComEtag(eq(5), anyOrNull())).thenReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto")) to etagLido)
            whenever(ordens.planoDeGeracao(5)).thenReturn(PlanoDeGeracao(emptySet(), emptyList(), emptyList()))
            whenever(ordens.retiradasFaltantes(eq(5), any())).thenReturn(faltantes)
            whenever(ordens.entregasDaOrdem(any(), any(), any())).thenReturn(listOf(br.andrew.sap.model.sap.documents.Delivery("C1", null, listOf(), "2") to 1060))
            whenever(ordens.updateIfMatch(any(), eq("5"), eq(etagLido))).thenReturn(true)
        }
    }

    // S1
    @Test
    fun `lotes da entrega faltante precisam existir para cada linha pendente e somar a quantidade que falta`() {
        fun lote(fatura: Int, linha: Int, vararg qtds: Double) = BatchesGroupByItemCode().also { g ->
            g.DocEntry = fatura; g.BaseType = 13; g.BaseLine = linha; g.ItemCode = "PAC1"
            g.Batches = qtds.map { q -> BatchStock("L1", q.toString(), "500.01") }
        }
        val faltantes = listOf(CarregamentoLinha(U_docEntryFatura = 60, U_baseLine = 1, U_qtdRetirada = 4.0, U_itemCode = "PAC1"))

        assertNull(CarregamentoService.validarLotesDasEntregas(faltantes, listOf(lote(60, 1, 1.0, 3.0))))
        // Lote das linhas ja cobertas e de pedidos pode vir junto: so conta a linha pendente.
        assertNull(CarregamentoService.validarLotesDasEntregas(faltantes, listOf(lote(60, 0, 10.0), lote(60, 1, 4.0))))
        assertTrue(CarregamentoService.validarLotesDasEntregas(faltantes, listOf(lote(60, 1, 6.0)))!!.contains("somam 6, mas a quantidade que falta entregar e 4"))
        assertTrue(CarregamentoService.validarLotesDasEntregas(faltantes, listOf(lote(60, 0, 4.0)))!!.contains("Informe o lote"))
        assertTrue(CarregamentoService.validarLotesDasEntregas(faltantes, emptyList())!!.contains("faltam 4"))
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        assertTrue(fonte.contains("validarLotesDasEntregas(faltantes, lotesAgrupados)?.let { throw RecusaDeNegocio(it) }"))
        assertTrue(fonte.contains("catch (e: RecusaDeNegocio)") && fonte.contains("mapOf(\"mensagem\" to e.message)"))
        assertTrue(fonte.contains("@GetMapping(\"/{id}/entregas-pendentes\")"))
    }

    @Test
    fun `entregas-pendentes devolve so as linhas que faltam, no formato das faturas do modal, com a quantidade restante`() {
        val sql = mock(SqlQueriesService::class.java)
        fun linhaFatura(linha: Int, item: String, retirada: Int) = mapOf("DocEntry" to 60, "DocNum" to 1060, "CardCode" to "C1", "CardName" to "Cliente",
            "DocDate" to "2026-11-01", "ItemCode" to item, "Dscription" to "Desc $item", "Retirada" to retirada, "UomCode" to "SC",
            "PesoLinha" to 100, "QtdFatura" to 10, "Name" to "Centro", "BaseLine" to linha, "WarehouseCode" to "500.01", "BaseType" to 13,
            "U_ORD_CARREGAMENTO" to 5, "Usage" to 9)
        fun saldo(linha: Int, retirada: Int) = mapOf("DocEntry" to 60, "BaseLine" to linha, "OpenQty" to 20, "Retirada" to retirada, "OrdemAberta" to 5)
        fun resp(vararg linhas: Map<String, Any?>) = OData(linkedMapOf("value" to linhas.toList()))
        whenever(sql.execute(eq("ord-carregamento-faturas.sql"), any<List<Parameter>>())).thenReturn(resp(linhaFatura(0, "PAC0", 10), linhaFatura(1, "PAC1", 6)))
        whenever(sql.execute(eq("fatura-reserva-saldo.sql"), any<List<Parameter>>())).thenReturn(resp(saldo(0, 10), saldo(1, 6)))
        whenever(sql.execute(eq("entregas-retiradas-ordem.sql"), any<List<Parameter>>()))
            .thenReturn(resp(mapOf("DocEntry" to 900, "Fatura" to 60, "FaturaLinha" to 0, "Quantidade" to 10),
                mapOf("DocEntry" to 901, "Fatura" to 60, "FaturaLinha" to 1, "Quantidade" to 2)))
        val odbc = mock(OdbcClient::class.java)
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = emptyList()))
        whenever(odbc.consultar(org.mockito.kotlin.argThat { contains("OUSG") }, any(), any())).thenReturn(QueryResponse(rows = listOf(mapOf("ID" to 9, "Usage" to "Venda"))))
        val servico = servicoComSpy(sql, odbc = odbc)
        doReturn(OData(linkedMapOf("DocEntry" to 5, "U_Status" to "Aberto", "ORD_CRG_LINHACollection" to listOf(
            mapOf("U_baseType" to 13, "U_docEntryFatura" to 60, "U_baseLine" to 0, "U_qtdRetirada" to 10.0, "U_itemCode" to "PAC0"),
            mapOf("U_baseType" to 13, "U_docEntryFatura" to 60, "U_baseLine" to 1, "U_qtdRetirada" to 6.0, "U_itemCode" to "PAC1"))))).whenever(servico).getById("5")

        val pendentes = servico.faturasPendentesDaOrdem(5)

        assertEquals(1, pendentes.size)
        val l = pendentes.first()
        assertEquals("60", l.DocEntry)
        assertEquals("PAC1", l.ItemCode)
        assertEquals(1, l.BaseLine!!.toInt())
        assertEquals("500.01", l.WarehouseCode)
        assertEquals(4.0, l.Quantity!!.toDouble(), 1e-9)
        assertEquals(40.0, l.Weight1!!.toDouble(), 1e-9)
        assertEquals("2026-11-01", l.docDate)
        assertEquals("Venda", l.UsageName)
    }

    // S3
    @Test
    fun `caminho misto fecha so a ordem de carregamento, nunca os pedidos de venda`() {
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        val ini = fonte.indexOf("private fun gerarEntregasFaltantes")
        val corpo = fonte.substring(ini, fonte.indexOf("private fun fecharPedidos", ini).takeIf { it > ini } ?: fonte.length)
        assertTrue(corpo.contains("\"U_Status\" to \"Fechado\""))
        assertFalse(corpo.contains("fecharPedidos("))
        // O fluxo normal continua fechando os pedidos.
        assertTrue(fonte.contains("pedidosFechaveis(pedidosParaFechar, it.first)"))
    }

    // S2 (status) e S5
    @Test
    fun `gerar em ordem com notas so anda com a ordem Aberta, e fechar so conta NF ja ligada a esta ordem`() {
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        assertTrue(fonte.contains("ordem.U_Status != \"Aberto\""))
        assertTrue(fonte.indexOf("val carregamentoAtual = ordemAberta(") in 0 until fonte.indexOf("carregamentoServico.planoDeGeracao(docEntry)"))

        val linhas = listOf(linha(10, 0, 5.0))
        val soltaNoSap = listOf(nota(500, 10, 0, 5.0, ordem = 0))
        // Planejamento do sincronizar-notas: a NF ainda sem vinculo conta (ela sera vinculada).
        assertTrue(CarregamentoService.pedidosSemNota(7, linhas, soltaNoSap).isEmpty())
        // Fechamento: NF sem vinculo nao conta; ligada a esta ordem conta; ligada a outra nao.
        assertEquals(listOf(10), CarregamentoService.pedidosSemNota(7, linhas, soltaNoSap, somenteVinculadas = true))
        assertTrue(CarregamentoService.pedidosSemNota(7, linhas, listOf(nota(500, 10, 0, 5.0, ordem = 7)), somenteVinculadas = true).isEmpty())
        assertEquals(listOf(10), CarregamentoService.pedidosSemNota(7, linhas, listOf(nota(500, 10, 0, 5.0, ordem = 99)), somenteVinculadas = true))
        // O membro usado por validarFechamento e pela geracao pede somenteVinculadas.
        val servico = java.io.File("src/main/kotlin/br/andrew/sap/services/logistica/CarregamentoService.kt").readText()
        assertTrue(servico.contains("pedidosSemNota(idOrdem, linhas, notas, somenteVinculadas = true)"))
    }

    // F4
    @Test
    fun `localidade e normalizada, percent vira consulta sem filtro e passar de 10 e detectavel`() {
        assertEquals(listOf("5"), CarregamentoService.localidadesDoFiltro("5"))
        assertEquals(listOf("5", "7"), CarregamentoService.localidadesDoFiltro(" 5, 7,5,"))
        assertEquals(listOf("%"), CarregamentoService.localidadesDoFiltro("5,%,7"))
        assertEquals(emptyList<String>(), CarregamentoService.localidadesDoFiltro(" "))
        assertEquals(emptyList<String>(), CarregamentoService.localidadesDoFiltro(null))
        val onze = (1..11).joinToString(",")
        assertTrue(CarregamentoService.localidadesDoFiltro(onze).size > CarregamentoService.MAX_LOCALIDADES)
        assertEquals(10, CarregamentoService.MAX_LOCALIDADES)
    }

    @Test
    fun `parametros da busca levam a lista de localidades e o sql usa IN`() {
        fun mapa(loc: String) = CarregamentoService.parametrosPedidos("2026-01-01", "2026-12-31", 2, loc, null, null, 0, 20, listOf(9), listOf(1))
        val varias = mapa("5,7")
        assertEquals("5", varias["localidade"])
        assertEquals(listOf("5", "7"), varias["localidades"])
        assertEquals("%", mapa("5,%")["localidade"])
        assertEquals(listOf("%"), mapa("5,%")["localidades"])
        assertEquals(listOf(""), mapa("")["localidades"])
        val sql = SqlResource.carregar("odbc/carregamento-pedidos.sql")
        assertTrue(sql.contains("IN (:localidades)"))
        assertEquals(Regex(""":(\w+)""").findAll(sql).map { it.groupValues[1] }.toSet(), varias.keys)
    }

    @Test
    fun `localidade repetida na URL chega como String separada por virgula nos dois endpoints`() {
        val recebido = org.springframework.format.support.DefaultFormattingConversionService()
            .convert(arrayOf("5", "7"), String::class.java)
        assertEquals("5,7", recebido)
        assertEquals(listOf("5", "7"), CarregamentoService.localidadesDoFiltro(recebido))
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        listOf("search-pedidos", "search-faturas").forEach { assertTrue(fonte.contains("\"/$it\"")) }
        assertEquals(2, Regex("localidadesDemais\\(localidadeFiltro\\)").findAll(fonte).count())
    }

    // F5
    @Test
    fun `custo de frete null enviado limpa, ausente nao mexe, valor vai`() {
        fun json(entrada: String) = mapper.writeValueAsString(mapper.readValue<Carregamento>(entrada))
        assertTrue(json("""{"DocEntry":3,"U_custoFrete":null}""").contains("\"U_custoFrete\":null"))
        assertFalse(json("""{"DocEntry":3}""").contains("U_custoFrete"))
        assertTrue(json("""{"DocEntry":3,"U_custoFrete":1234.5}""").contains("\"U_custoFrete\":1234.5"))
        assertEquals(1, Regex("U_custoFrete").findAll(json("""{"DocEntry":3,"U_custoFrete":null}""")).count())
        assertFalse(json("""{"DocEntry":3,"U_custoFrete":null}""").contains("custoFreteEnviado"))
    }

    // F6 e T3/T4
    @Test
    fun `hidratacao da ordem traz a data do pedido e a linha mapeia DocDate, localidade e nome`() {
        assertTrue(view("ord-carregamento.sql").contains("\"T0\".\"DocDate\""))
        assertTrue(view("ord-carregamento-faturas.sql").contains("o.\"DocDate\""))
        val pedido = OData(linkedMapOf<String, Any?>("DocEntry" to 1, "CardCode" to "C1", "DocDate" to "2026-12-01T00:00",
            "U_LocalidadeS" to "5", "Name" to "Centro")).tryGetValue<OrderSales>()
        assertEquals("2026-12-01T00:00", pedido.docDate)
        assertEquals("Centro", pedido.Name)
        assertEquals(5, pedido.U_LocalidadeS!!.toInt())
    }

    private fun ret(fatura: Int, linha: Int, qtd: Double) = CarregamentoLinha(U_docEntryFatura = fatura, U_baseLine = linha, U_qtdRetirada = qtd)
    private fun ent(doc: Int, data: String, fatura: Int, linha: Int, qtd: Double, vinculo: Int = 0) =
        EntregaCandidata(doc, "${data}T00:00", vinculo, 13, fatura, linha, qtd)

    private fun entregas(entregas: List<EntregaCandidata>, retiradas: List<CarregamentoLinha>, gravadas: MutableList<Int> = mutableListOf(),
                         atual: (Int) -> Int = { 0 }) =
        CarregamentoService.vincularEntregas(7, retiradas, entregas, java.time.LocalDate.parse("2026-12-10"),
            { LeituraNota(atual(it), etagLido) }) { e, _ -> gravadas += e; true }

    @Test
    fun `entregas - a mais proxima da data da ordem entra primeiro e a que estoura a quantidade vira conflito`() {
        val gravadas = mutableListOf<Int>()
        val (vinc, conf) = entregas(listOf(ent(1, "2026-12-01", 50, 0, 10.0), ent(2, "2026-12-09", 50, 0, 10.0),
            ent(3, "2026-12-15", 50, 0, 10.0)), listOf(ret(50, 0, 20.0)), gravadas)
        assertEquals(listOf(2, 3), vinc)
        assertEquals(listOf(1), conf)
        assertEquals(listOf(2, 3), gravadas)
    }

    @Test
    fun `entregas - parcial e liberada e o ja ligado a esta ordem conta no acumulado`() {
        val (vinc, conf) = entregas(listOf(ent(1, "2026-12-10", 50, 0, 4.0), ent(9, "2026-11-01", 50, 0, 8.0, vinculo = 7),
            ent(2, "2026-12-11", 50, 0, 4.0)), listOf(ret(50, 0, 14.0)))
        assertEquals(listOf(1), vinc)
        assertEquals(listOf(2), conf)
    }

    @Test
    fun `entregas - a ligada a outra ordem nao e tocada e a que passa a outra ordem na releitura e ignorada`() {
        val gravadas = mutableListOf<Int>()
        val (vinc, conf) = entregas(listOf(ent(1, "2026-12-10", 50, 0, 5.0, vinculo = 99), ent(2, "2026-12-10", 50, 0, 5.0)),
            listOf(ret(50, 0, 10.0)), gravadas, atual = { 99 })
        assertTrue(vinc.isEmpty() && conf.isEmpty() && gravadas.isEmpty())
    }

    @Test
    fun `entregas - segunda rodada nao grava de novo`() {
        val retiradas = listOf(ret(50, 0, 10.0))
        val g1 = mutableListOf<Int>()
        assertEquals(listOf(1), entregas(listOf(ent(1, "2026-12-10", 50, 0, 10.0)), retiradas, g1).first)
        val g2 = mutableListOf<Int>()
        val (vinc, conf) = entregas(listOf(ent(1, "2026-12-10", 50, 0, 10.0, vinculo = 7)), retiradas, g2)
        assertTrue(vinc.isEmpty() && conf.isEmpty() && g2.isEmpty())
    }

    @Test
    fun `entregas - entrega de varias linhas so liga se couber em todas`() {
        val retiradas = listOf(ret(50, 0, 10.0), ret(50, 1, 5.0))
        val gravadas = mutableListOf<Int>()
        val (vinc, conf) = entregas(listOf(
            ent(1, "2026-12-10", 50, 0, 10.0), ent(1, "2026-12-10", 50, 1, 6.0),
            ent(2, "2026-12-10", 50, 0, 10.0), ent(2, "2026-12-10", 50, 1, 5.0)), retiradas, gravadas)
        assertEquals(listOf(2), vinc)
        assertEquals(listOf(1), conf)
        assertEquals(listOf(2), gravadas)
    }

    @Test
    fun `entregas - entrega com linha fora das retiradas da ordem vira conflito mesmo com a outra linha cabendo`() {
        val gravadas = mutableListOf<Int>()
        val (vinc, conf) = entregas(listOf(
            ent(1, "2026-12-10", 50, 0, 10.0), ent(1, "2026-12-10", 50, 1, 5.0),
            ent(2, "2026-12-10", 50, 0, 10.0), EntregaCandidata(2, "2026-12-10T00:00", 0, -1, -1, -1, 3.0),
            ent(3, "2026-12-10", 50, 0, 10.0)), listOf(ret(50, 0, 10.0)), gravadas)
        assertEquals(listOf(1, 2), conf)
        assertEquals(listOf(3), vinc)
        assertEquals(listOf(3), gravadas)
    }

    @Test
    fun `entregas - a consulta so traz entrega ativa de linha de retirada desta ordem, pelo sap-odbc`() {
        val sql = br.andrew.sap.services.odbc.SqlResource.carregar("odbc/entregas-candidatas-retiradas-ordem.sql")
        assertNull(ClassPathResource("views/carregamento/entregas-candidatas-retiradas-ordem.sql").takeIf { it.exists() })
        assertFalse(java.io.File("src/main/kotlin").walkTopDown().filter { it.isFile }.any { it.readText().contains("sqlQueriesService.getAll(\"entregas-candidatas") })
        val linha = CarregamentoService.entregaCandidata(mapOf("DocEntry" to 7.0, "DocDate" to "2026-12-10", "Vinculo" to 0, "TipoBase" to 13,
            "Fatura" to java.math.BigDecimal("50"), "FaturaLinha" to 1.0, "Quantidade" to java.math.BigDecimal("2.5")))
        assertEquals(listOf(7, 0, 13, 50, 1), listOf(linha.DocEntry, linha.Vinculo, linha.TipoBase, linha.Fatura, linha.FaturaLinha))
        assertEquals(2.5, linha.Quantidade, 1e-9)
        assertTrue(sql.contains("\"CANCELED\" = 'N'") && sql.contains("\"BaseType\" = 13") && sql.contains("@ORD_CRG_LINHA") && sql.contains("EXISTS"))
        assertTrue(sql.contains("\"TipoBase\"") && sql.indexOf("FROM \"DLN1\" l") < sql.indexOf("EXISTS"))
        assertFalse(sql.contains("--") || sql.contains("/*"))
    }
}
