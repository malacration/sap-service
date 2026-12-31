package br.andrew.sap.services.comercial.correcao

import JournalEntry
import br.andrew.sap.controllers.comercial.CorrecaoPendenciaController
import br.andrew.sap.controllers.comercial.PedidoLiberacaoContrato
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.comercial.InternalReconciliations
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.*
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.devolucao.Reclassificacao
import br.andrew.sap.services.comercial.devolucao.v2.AcoesDevolucaoServiceLayer
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.ResultadoRedutora
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.rastreio.EventoContratoService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.model.transaction.UpdateTransactionCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.*
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal

class CorrecaoPendenciaServiceTest {
    private val catalogo = CatalogoCorrecoes("SBOGRUPOROVEMA")
    private val consulta = mock<CorrecaoPendenciaConsulta>()
    private val batch = mock<BatchService>()
    private val invoices = mock<InvoiceService>()
    private val devolucoes = mock<CreditNotesService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val redutora = mock<ApropriacaoDevolucaoService>()
    private val spread = mock<BaixaSpreadVendaFuturaService>()
    private val status = mock<StatusContratoVendaFuturaService>()
    private val contratos = mock<ContratoVendaFuturaService>()
    private val adiantamentos = mock<DownPaymentService>()
    private val apropriacao = mock<ApropriacaoVendaFuturaService>()
    private val eventos = mock<EventoContratoService>()
    private val historico = HistoricoContratoService(eventos).also { it.executor = java.util.concurrent.Executor { r -> r.run() } }
    private val lotes = mutableListOf<BatchList>()
    private val admin = User("1", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(), listOf("admin"))

    /** SAP de mentira: a marca passa a existir quando um lote com ela e aceito; [depois] = foto depois da conclusao. */
    private var gravada = mutableSetOf<String>()
    private val concluidas = mutableSetOf<String>()
    /** Codes que o SAP aceitou no historico. */
    private val historicoSap = mutableSetOf<String>()

    @org.junit.jupiter.api.BeforeEach
    fun historicoAceita() { whenever(eventos.save(any())).doAnswer { historicoSap += it.getArgument<EventoContrato>(0).Code; OData() } }

    private val atual = mutableMapOf<String, Foto>()

    private fun service(habilitada: Boolean = true, tn7: Boolean = true, lista: CatalogoCorrecoes = catalogo) = CorrecaoPendenciaService(lista, consulta,
        TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true), batch, invoices, adiantamentos,
        mock<JournalEntriesService>(), mock<InternalReconciliationsService>(), mock<AcoesDevolucaoServiceLayer>().also {
            whenever(it.cancelarConciliacao).doReturn(mock()); whenever(it.cancelarNotaComData).doReturn(mock())
        }, conciliacao, redutora, spread, mock<DevolucaoAdiantamentoService>(), eventos, historico, apropriacao, status,
        contratos, devolucoes, "5.1.1.010.00003", habilitada, tn7)

    private fun odata(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(v)))

    private fun cenario(id: String, periodoAberto: Boolean = true) = cenario(catalogo.buscar(id)!!, periodoAberto)

    private fun cenario(item: CorrecaoPendencia, periodoAberto: Boolean): CorrecaoPendencia {
        val id = item.id
        atual[id] = item.esperado
        whenever(consulta.periodo()).doReturn(PeriodoHoje("2026-12-22", periodoAberto))
        whenever(consulta.marcas(any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0).associate { it.id to MarcaCorrecao(it.id in gravada, emptyList(), it.id in concluidas || it.codigoConclusao in historicoSap) } }
        whenever(consulta.fotos(any(), any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0).associate { it.id to (atual[it.id] ?: it.esperado) } }
        whenever(batch.run(any<BatchList>())).doAnswer {
            lotes += it.getArgument<BatchList>(0)
            if (lotes.last().any { o -> o.payload is EventoContrato }) gravada += id
            emptyList<BatchResponse>()
        }
        item.esperado.documentos("NOTA", "NOTA_CANCELADA").singleOrNull()?.let { n ->
            whenever(invoices.getById(n.docEntry)).doReturn(odata(Invoice("CLIENTE", null, listOf(), "4").also {
                it.docEntry = n.docEntry; it.docNum = n.docNum; it.U_venda_futura = item.contrato; it.DocTotal = n.valor.toPlainString()
            }))
        }
        whenever(conciliacao.reclassificacao(any())).doReturn(Reclassificacao(1298038, "VFET"))
        whenever(redutora.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doAnswer {
            atual[id] = fechada(item); ResultadoRedutora()
        }
        return item
    }

    private fun fechada(item: CorrecaoPendencia) = item.esperado.copy(
        documentos = item.esperado.documentos.filter { it.tipo != "APROPRIACAO" && it.tipo != "SAQUE" &&
            !(item.classe == ClasseCorrecao.ENTREGA_CANCELADA_APROPRIADA && it.tipo == "VFEC") },
        partidas = item.esperado.partidas.map { it.copy(abertoDebito = BigDecimal.ZERO, abertoCredito = BigDecimal.ZERO) })

    /** Contrato 414: a rotina nao ve a devolucao avulsa 2638, e aceitar pela metade apropriaria R$ 3.000,00 de mercadoria devolvida. */
    @Test
    fun `devolucao avulsa so pode ser aceita como feita a mao quando nada falta`() {
        val item = cenario("C8-68403")
        fun andamento() = service().andamentoSemGravar(listOf(item)).getValue(item.id)
        val orin = item.esperado.documentos("ORIN").single()
        val devolucaoCancelada = item.esperado.copy(documentos = item.esperado.documentos - orin, conciliacoes = emptyList(),
            partidas = item.esperado.partidas.filter { it.transId != orin.transId }
                .map { if (it.transId == item.esperado.documentos("NOTA").single().transId) it.copy(abertoDebito = it.debito, conciliacoes = emptyList()) else it })
        val outroContrato = item.esperado.copy(documentos = item.esperado.documentos.map { if (it == orin) it.copy(contrato = 1) else it })
        listOf(devolucaoCancelada, outroContrato).forEach {
            atual[item.id] = it
            assertEquals(SituacaoCorrecao.DIVERGENTE, situacao(item.id).situacao)
            assertEquals(AndamentoCorrecao.PENDENTE, andamento())
        }
        atual[item.id] = fechada(item)
        assertEquals(AndamentoCorrecao.SEM_MARCA, andamento())
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `aplica em um lote so com a marca no fim e a segunda vez nao grava nada`() {
        cenario("C3-60689")
        val service = service()
        service.aplicar("C3-60689", admin)

        val lote = lotes.single()
        assertEquals(5, lote.size)
        val evento = lote.last().payload as EventoContrato
        assertEquals("CORRECAO-C3-60689-C131", evento.Code)
        assertEquals("CORRECAO_APLICADA", evento.U_Tipo)
        val vfdv = lote.map { it.payload }.filterIsInstance<JournalEntry>().single()
        assertEquals(listOf("VFDV", "2928", "CORRECAO-C3-60689-C131", "2026-12-22", "2026-12-22", "2026-12-22"),
            listOf(vfdv.TransactionCode, vfdv.Reference, vfdv.Reference2, vfdv.ReferenceDate, vfdv.taxDate, vfdv.DueDate))
        assertTrue(vfdv.journalEntryLines.all { it.ShortName == "CLIENTE" })
        assertEquals(vfdv.journalEntryLines.sumOf { l -> l.debit }, vfdv.journalEntryLines.sumOf { l -> l.Credit })
        assertEquals(SituacaoCorrecao.APLICADA, service.previa().itens.single { it.id == "C3-60689" }.situacao)
        assertTrue(service.concluida("C3-60689"))

        service.aplicar("C3-60689", admin)
        assertEquals(1, lotes.size)
    }

    @Test
    fun `qualquer diferenca recusa sem gravar`() {
        val item = cenario("C3-60689")
        val vfec = item.esperado.partidas.first { it.abertoCredito.signum() > 0 }
        listOf(
            item.esperado.copy(partidas = item.esperado.partidas.map { if (it == vfec) it.copy(abertoCredito = it.abertoCredito - BigDecimal("0.01")) else it }),
            item.esperado.copy(documentos = item.esperado.documentos + DocumentoFoto("VFDV", 9, "2928", 9, item.valor)),
            item.esperado.copy(conciliacoes = emptyList()),
        ).forEach { foto ->
            atual[item.id] = foto
            val erro = assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
            assertEquals("CORRECAO_DIVERGENTE", erro.codigo)
            assertTrue("nada foi gravado" in erro.message!!)
            assertEquals(SituacaoCorrecao.DIVERGENTE, service().previa().itens.single { it.id == item.id }.situacao)
        }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `desligada, fora da lista ou com periodo fechado nao grava`() {
        cenario("C3-60689", periodoAberto = false)
        assertTrue("desligada" in assertThrows<IllegalStateException> { service(false).aplicar("C3-60689", admin) }.message!!)
        assertThrows<IllegalArgumentException> { service().aplicar("C3-1", admin) }
        assertTrue("período" in assertThrows<IllegalStateException> { service().aplicar("C3-60689", admin) }.message!!)
        assertTrue("período" in service().previa().impedimento!!)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `queda depois do lote continua da conclusao`() {
        val item = cenario("C3-60689")
        whenever(conciliacao.conciliar(any(), any())).doThrow(IllegalStateException("SAP fora")).doReturn(null)
        val erro = assertThrows<CorrecaoIncompletaException> { service().aplicar(item.id, admin) }
        assertEquals("GRAVADO_PARCIAL", erro.codigo)
        atual[item.id] = item.esperado.copy(documentos = item.esperado.documentos.filter { it.tipo != "APROPRIACAO" && it.tipo != "SAQUE" })
        assertEquals(SituacaoCorrecao.INCOMPLETA, service().previa().itens.single { it.id == item.id }.situacao)
        service().aplicar(item.id, admin)
        assertEquals(1, lotes.size)
        assertEquals(SituacaoCorrecao.APLICADA, service().previa().itens.single { it.id == item.id }.situacao)
    }

    @Test
    fun `saldo que continua aberto depois da conclusao nao vira sucesso`() {
        cenario("C2-65456")
        whenever(redutora.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doReturn(ResultadoRedutora())
        assertThrows<CorrecaoIncompletaException> { service().aplicar("C2-65456", admin) }
    }

    @Test
    fun `lote recusado pelo SAP nao marca a correcao`() {
        cenario("C3-60689")
        whenever(batch.run(any<BatchList>())).doThrow(IllegalStateException("recusado"))
        val erro = assertThrows<IllegalStateException> { service().aplicar("C3-60689", admin) }
        assertTrue(erro !is CorrecaoIncompletaException)
        assertEquals(SituacaoCorrecao.PRONTA, service().previa().itens.single { it.id == "C3-60689" }.situacao)
    }

    @Test
    fun `recredito antigo concilia cliente e conta no mesmo lote`() {
        val item = cenario("C4-62395")
        whenever(batch.run(any<BatchList>())).doAnswer { lotes += it.getArgument<BatchList>(0); gravada += item.id; atual[item.id] = fechada(item); emptyList<BatchResponse>() }
        service().aplicar(item.id, admin)
        val conciliacoes = lotes.single().map { it.payload }.filterIsInstance<InternalReconciliations>()
        assertEquals(listOf("coaCard", "coaAccount"), conciliacoes.map { it.cardOrAccount })
        assertEquals(setOf("2.1.2.001.00001"), conciliacoes[1].internalReconciliationOpenTransRows!!.map { it.shortName }.toSet())
        conciliacoes.forEach { c -> assertEquals(1, c.internalReconciliationOpenTransRows!!.groupBy { it.creditOrDebit }
            .values.map { l -> l.sumOf { it.reconcileAmount!!.toBigDecimal() }.stripTrailingZeros() }.toSet().size) }
    }

    @Test
    fun `centavos usam a baixa existente com a diferenca exata`() {
        val item = cenario("A1-70537")
        whenever(spread.baixarComSpread(any(), any(), any())).doReturn(BaixaSpreadResultado(1, "2", item.valor, 3))
        service().aplicar(item.id, admin)
        verify(spread).baixarComSpread(item.notas.single(), item.valor, "Fulano")
        verify(batch, never()).run(any<BatchList>())
    }

    /** A perda e a apropriacao entraram; a conciliacao nao. */
    private fun interrompida(item: CorrecaoPendencia, apropriado: BigDecimal = item.esperado.documentos("NOTA").single().valor - item.valor) =
        item.esperado.copy(
            documentos = item.esperado.documentos + DocumentoFoto("APROPRIACAO", 900, "75999", 901, apropriado) +
                DocumentoFoto("SAQUE", 10, "3000", 900, apropriado, item.contrato),
            partidas = item.esperado.partidas + PartidaFoto(901, 0, "2.1.2.001.00004", true, BigDecimal.ZERO, apropriado, BigDecimal.ZERO, apropriado) +
                PartidaFoto(901, 1, "2.1.2.001.00001", false, apropriado, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, listOf(700)),
            conciliacoes = item.esperado.conciliacoes + ConciliacaoFoto(700, 16, listOf("800/1", "901/1")))

    private fun spreadPronto(item: CorrecaoPendencia) = interrompida(item).let { f -> f.copy(
        documentos = f.documentos.map { if (it.tipo == "VFET") it.copy(tipo = "VFEC") else it },
        partidas = f.partidas.map { it.copy(abertoDebito = BigDecimal.ZERO, abertoCredito = BigDecimal.ZERO) }) }

    private fun situacao(id: String) = service().previa().itens.single { it.id == id }

    @Test
    fun `baixa com spread parada antes da conciliacao continua e diz o que foi gravado`() {
        val item = cenario("A1-70537")
        whenever(spread.baixarComSpread(any(), any(), any())).doAnswer { atual[item.id] = interrompida(item); throw IllegalStateException("tempo esgotado") }
            .doAnswer { atual[item.id] = spreadPronto(item); BaixaSpreadResultado(900, "75999", item.valor, 3) }

        val erro = assertThrows<CorrecaoIncompletaException> { service().aplicar(item.id, admin) }
        assertEquals("GRAVADO_PARCIAL", erro.codigo)
        assertTrue("O ajuste e a apropriação já foram gravados" in erro.message!! && "nada foi gravado" !in erro.message!!)
        verify(eventos, never()).save(any())
        situacao(item.id).let {
            assertEquals(SituacaoCorrecao.INCOMPLETA, it.situacao)
            assertTrue(it.divergencias.any { d -> "75999 ainda não foi conciliada" in d }, it.divergencias.toString())
        }

        assertEquals(listOf(900, 3), service().aplicar(item.id, admin).documentos.map { it.docEntry })
        verify(spread, times(2)).baixarComSpread(item.notas.single(), item.valor, "Fulano")
        assertEquals(SituacaoCorrecao.APLICADA, situacao(item.id).situacao)
    }

    @Test
    fun `falha da baixa com spread so diz que nada mudou depois de conferir`() {
        val item = cenario("A1-70537")
        whenever(spread.baixarComSpread(any(), any(), any())).doThrow(IllegalStateException("diferença maior que o spread"))
        assertEquals("diferença maior que o spread", assertThrows<IllegalStateException> { service().aplicar(item.id, admin) }.message)

        // resposta perdida com o SAP ainda igual: o lote pode entrar depois
        whenever(spread.baixarComSpread(any(), any(), any())).doThrow(org.springframework.web.client.ResourceAccessException("read timed out"))
        assertThrows<OperacaoIncertaException> { service().aplicar(item.id, admin) }

        // resposta perdida, mas a baixa terminou
        whenever(spread.baixarComSpread(any(), any(), any())).doAnswer { atual[item.id] = spreadPronto(item); throw IllegalStateException("tempo esgotado") }
        assertEquals(listOf(900), service().aplicar(item.id, admin).documentos.map { it.docEntry })
    }

    @Test
    fun `falha da baixa sem conseguir reler o SAP e incerta`() {
        val item = cenario("A1-70537")
        whenever(spread.baixarComSpread(any(), any(), any())).doAnswer {
            whenever(consulta.fotos(any(), any())).doThrow(IllegalStateException("odbc fora")); throw IllegalStateException("tempo esgotado") }
        assertEquals("RESULTADO_INCERTO", assertThrows<OperacaoIncertaException> { service().aplicar(item.id, admin) }.codigo)
    }

    @Test
    fun `apropriacao de outro valor ou com outra mudanca nao e continuada`() {
        val item = cenario("A1-70537")
        val nota = item.esperado.documentos("NOTA").single()
        listOf(interrompida(item, nota.valor - item.valor - BigDecimal("0.01")), interrompida(item, nota.valor + BigDecimal("0.01")),
            interrompida(item).let { it.copy(documentos = it.documentos + DocumentoFoto("ORIN", 5, "5", 5, BigDecimal.ONE)) }).forEach { foto ->
            atual[item.id] = foto
            assertEquals(SituacaoCorrecao.DIVERGENTE, situacao(item.id).situacao)
            val erro = assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
            assertTrue("nada foi gravado" !in erro.message!! && "esta tentativa não gravou nada" in erro.message!!)
        }
        verify(spread, never()).baixarComSpread(any(), any(), any())
    }

    @Test
    fun `devolucao parcial espera a TN 7 nova`() {
        listOf("C1-68037", "C1-75259").forEach { id ->
            cenario(id)
            val erro = assertThrows<OperacaoNaoGravadaException> { service(tn7 = false).aplicar(id, admin) }
            assertTrue("sap-sql" in erro.message!!)
            assertTrue("sap-sql" in service(tn7 = false).previa().itens.single { it.id == id }.observacao!!)
            assertTrue("sap-sql" !in situacao(id).observacao.orEmpty())
        }
        assertEquals(emptyList<BatchList>(), lotes)
        assertEquals(2, service(tn7 = false).previa().itens.count { "sap-sql" in it.observacao.orEmpty() })
    }

    @Test
    fun `correcao concluida nao reabre com o movimento normal do contrato`() {
        val item = cenario("C3-60689")
        service().aplicar(item.id, admin)
        verify(eventos).save(argThat { Code == "CORRECAO-OK-C3-60689-C131" })

        concluidas += item.id
        atual[item.id] = item.esperado
        assertEquals(SituacaoCorrecao.APLICADA, situacao(item.id).situacao)
        clearInvocations(conciliacao, redutora)
        service().aplicar(item.id, admin)
        assertEquals(1, lotes.size)
        verifyNoInteractions(conciliacao, redutora)

        // sem lote, a marca so existe depois do sucesso
        val status = cenario("C12-585")
        gravada += status.id
        assertEquals(SituacaoCorrecao.APLICADA, situacao(status.id).situacao)
    }

    @Test
    fun `andamento conta como concluido o que o historico prova ou o SAP ja mostra terminado`() {
        val item = cenario("C3-60689")
        fun andamento(i: CorrecaoPendencia = item) = service().andamento(listOf(i)).getValue(i.id)
        assertEquals(AndamentoCorrecao.PENDENTE, andamento())

        // em lote, resolvida a mao vira divergencia: o SAP nao diz se foi a mesma correcao
        atual[item.id] = fechada(item)
        assertEquals(AndamentoCorrecao.SEM_MARCA, andamento())
        val centavos = cenario("A1-70537")
        atual[centavos.id] = spreadPronto(centavos)
        assertEquals(SituacaoCorrecao.APLICADA, situacao(centavos.id).situacao)
        verify(eventos).save(argThat { Code == centavos.codigoConclusao })
        assertEquals(AndamentoCorrecao.CONCLUIDA, andamento(centavos))
        gravada += centavos.id
        clearInvocations(eventos)
        assertEquals(AndamentoCorrecao.CONCLUIDA, andamento(centavos))
        verify(eventos, never()).save(any())

        // a marca do lote entra antes das conciliacoes: sozinha nao libera
        gravada += item.id
        atual[item.id] = item.esperado
        assertEquals(AndamentoCorrecao.PENDENTE, andamento())
        verify(eventos, never()).save(any())

        // terminou sem a linha de conclusao: vale o SAP de agora e a linha e completada
        atual[item.id] = fechada(item)
        assertEquals(AndamentoCorrecao.CONCLUIDA, andamento())
        verify(eventos).save(argThat { Code == "CORRECAO-OK-C3-60689-C131" })

        concluidas += item.id
        atual[item.id] = item.esperado
        assertEquals(AndamentoCorrecao.CONCLUIDA, andamento())
    }

    @Test
    fun `andamento sem gravar so le e diz o que falta entrar no historico`() {
        val item = cenario("C3-60689")
        val centavos = cenario("A1-70537")
        fun andamento(i: CorrecaoPendencia) = service().andamentoSemGravar(listOf(i)).getValue(i.id)
        assertEquals(AndamentoCorrecao.PENDENTE, andamento(item))
        atual[item.id] = fechada(item)
        assertEquals(AndamentoCorrecao.SEM_MARCA, andamento(item))
        gravada += item.id
        atual[centavos.id] = spreadPronto(centavos)
        listOf(item, centavos).forEach { assertEquals(AndamentoCorrecao.SEM_REGISTRO, andamento(it), it.id) }
        concluidas += listOf(item.id, centavos.id)
        listOf(item, centavos).forEach { assertEquals(AndamentoCorrecao.CONCLUIDA, andamento(it), it.id) }
        verify(eventos, never()).save(any())
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `marca perdida das classes sem lote aparece no resultado`() {
        val item = cenario("A1-70537")
        whenever(spread.baixarComSpread(any(), any(), any())).doReturn(BaixaSpreadResultado(1, "2", item.valor, 3))
        whenever(eventos.save(any())).doThrow(IllegalStateException("SAP fora"))
        assertTrue("continua fora das rotinas" in service().aplicar(item.id, admin).avisos.single())
        whenever(eventos.save(any())).doThrow(IllegalStateException("-2035 This entry already exists"))
        assertEquals(emptyList<String>(), service().aplicar(item.id, admin).avisos)
    }

    @Test
    fun `linha que depende de outra aguarda ate todas estarem aplicadas`() {
        val item = cenario("C7-71949")
        fun aplicada(id: String) { gravada += id; atual[id] = fechada(catalogo.buscar(id)!!) }
        situacao(item.id).let {
            assertEquals(SituacaoCorrecao.AGUARDANDO, it.situacao)
            assertEquals(listOf("C3-61846", "C2-65175"), it.aguarda)
        }
        aplicada("C3-61846")
        assertEquals(listOf("C2-65175"), situacao(item.id).aguarda)
        aplicada("C2-65175")
        situacao(item.id).let { assertEquals(SituacaoCorrecao.PRONTA to emptyList<String>(), it.situacao to it.aguarda) }

        // comecou ou mudou no SAP: a situacao propria vale mais que a espera
        gravada -= "C2-65175"
        atual[item.id] = Foto()
        assertEquals(SituacaoCorrecao.DIVERGENTE, situacao(item.id).situacao)
        gravada += item.id
        assertEquals(SituacaoCorrecao.INCOMPLETA, situacao(item.id).situacao)
        assertEquals(8 - 1, service().previa().itens.count { it.situacao == SituacaoCorrecao.AGUARDANDO })
    }

    @Test
    fun `apropriacao recusada depois da marca nao diz que a nota foi apropriada`() {
        val item = cenario("C7-73066")
        whenever(adiantamentos.adiantamentosAbertos(any<Invoice>())).doReturn(listOf(
            br.andrew.sap.model.sap.documents.DownPayment("CLIENTE", null, listOf(), "4").also { it.docEntry = 1; it.DocTotal = "1220.40"; it.apropriado = BigDecimal.ZERO }))
        whenever(apropriacao.apropriacoesAtivas(any())).doReturn(emptyList())
        val erro = assertThrows<CorrecaoIncompletaException> { service().aplicar(item.id, admin) }
        assertTrue("a nota ainda não foi apropriada" in erro.message!!, erro.message)
        assertTrue("iniciada" in (lotes.single().last().payload as EventoContrato).U_Detalhe!!)
        verify(eventos, never()).save(any())
    }

    @Test
    fun `entrega sem adiantamento que cubra nao grava nem a marca`() {
        cenario("C7-73066")
        whenever(adiantamentos.adiantamentosAbertos(any())).doReturn(emptyList())
        assertThrows<CorrecaoDivergenteException> { service().aplicar("C7-73066", admin) }
        verify(batch, never()).run(any<BatchList>())
        verify(apropriacao, never()).conciliar(any(), any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `nota reentregue espera as outras correcoes do contrato e o adiantamento`() {
        val item = cenario("C7-71949")
        assertEquals(listOf("C3-61846", "C2-65175"), item.depoisDe)
        val erro = assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
        assertTrue("Aplique antes C3-61846, C2-65175" in erro.message!!)

        gravada += "C2-65175"
        atual["C2-65175"] = fechada(catalogo.buscar("C2-65175")!!)
        assertTrue("Aplique antes C3-61846," in assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }.message!!)

        gravada += "C3-61846"
        atual["C3-61846"] = fechada(catalogo.buscar("C3-61846")!!)
        fun adiantamento(total: String) = whenever(adiantamentos.adiantamentosAbertos(any<Invoice>())).doReturn(listOf(
            br.andrew.sap.model.sap.documents.DownPayment("CLIENTE", null, listOf(), "4").also { it.docEntry = 1; it.DocTotal = total; it.apropriado = BigDecimal.ZERO }))
        adiantamento("16299.99")
        assertTrue("faltam R$ 0,01" in assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }.message!!)
        assertEquals(emptyList<BatchList>(), lotes)
        verify(apropriacao, never()).conciliar(any(), any(), any(), anyOrNull(), anyOrNull(), any())
        assertEquals(setOf("C2-65175", "C3-61846"), gravada)
    }

    @Test
    fun `situacao do contrato so muda se o servico de status concordar`() {
        val item = cenario("C12-585")
        whenever(status.reabrirSeEntregaDesfeita(eq(585), anyOrNull(), anyOrNull(), any())).doReturn(null)
        assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
        whenever(status.reabrirSeEntregaDesfeita(eq(585), anyOrNull(), anyOrNull(), any())).doReturn(Status.aberto)
        service().aplicar(item.id, admin)
        atual[item.id] = Foto(statusContrato = "aberto")
        assertTrue(service().concluida(item.id))
    }

    @Test
    fun `contrato so vira entregue sem item pendente`() {
        cenario("C12-353")
        whenever(contratos.getById(353)).doReturn(odata(br.andrew.sap.model.self.vendafutura.Contrato(1, "CLIENTE", mutableListOf(), 7, "Cliente", 2, 0.0)
            .also { it.U_status = Status.aberto; it.DocEntry = 353 }))
        whenever(consulta.itensPendentes(353)).doReturn(listOf("PAC0000123"))
        assertTrue("PAC0000123" in assertThrows<CorrecaoDivergenteException> { service().aplicar("C12-353", admin) }.message!!)
        verify(status, never()).atualizar(any(), any(), any(), anyOrNull(), anyOrNull())
        whenever(consulta.itensPendentes(353)).doReturn(emptyList())
        service().aplicar("C12-353", admin)
        verify(status).atualizar(eq(353), eq(Status.entregue), eq(Status.aberto), anyOrNull(), anyOrNull())
    }

    private fun contrato(numero: Int, situacao: Status) = whenever(contratos.getById(numero)).doReturn(odata(
        br.andrew.sap.model.self.vendafutura.Contrato(1, "CLIENTE", mutableListOf(), 7, "Cliente", 2, 0.0).also { it.U_status = situacao; it.DocEntry = numero }))

    private fun nadaGravado() {
        verify(status, never()).atualizar(any(), any(), any(), anyOrNull(), anyOrNull())
        verify(batch, never()).run(any<BatchList>())
        verify(eventos, never()).save(any())
    }

    @Test
    fun `situacao que a rotina ja mudou aparece como aplicada e aplicar so grava a conclusao`() {
        listOf("C12-353" to "entregue", "C12-353" to "concluido", "C12-585" to "aberto").forEach { (id, situacao) ->
            cenario(id)
            atual[id] = Foto(statusContrato = situacao)
            val linha = service().previa().itens.single { it.id == id }
            assertEquals(SituacaoCorrecao.APLICADA, linha.situacao, "$id $situacao")
            assertEquals(emptyList<String>(), linha.divergencias, "$id $situacao")
            historicoSap.clear()
            assertTrue("Nada a fazer" in service().aplicar(id, admin).avisos.single(), "$id $situacao")
            verify(eventos, times(2)).save(argThat { Code == "CORRECAO-OK-$id-C${catalogo.buscar(id)!!.contrato}" })
            verifyNoMoreInteractions(eventos)
            clearInvocations(eventos)
            atual.clear(); historicoSap.clear()
        }
        verify(status, never()).reabrirSeEntregaDesfeita(any(), anyOrNull(), anyOrNull(), any())
        nadaGravado()
    }

    @Test
    fun `situacao que muda entre a conferencia e a gravacao e recusada sem gravar`() {
        cenario("C12-353")
        whenever(consulta.itensPendentes(353)).doReturn(emptyList())
        listOf(Status.entregue, Status.concluido, Status.cancelado).forEach { situacao ->
            contrato(353, situacao)
            val erro = assertThrows<CorrecaoDivergenteException>(situacao.name) { service().aplicar("C12-353", admin) }
            assertTrue("nada foi gravado" in erro.message!!)
        }
        cenario("C12-585")
        whenever(status.reabrirSeEntregaDesfeita(eq(585), anyOrNull(), anyOrNull(), any())).doReturn(null)
        assertTrue("nada foi gravado" in assertThrows<CorrecaoDivergenteException> { service().aplicar("C12-585", admin) }.message!!)
        nadaGravado()
    }

    private val deSituacao = catalogo.itens.filter { it.classe == ClasseCorrecao.STATUS_CONTRATO }
    private fun andamento(item: CorrecaoPendencia) = service().andamento(listOf(item)).getValue(item.id)

    @Test
    fun `situacao certa conta como terminada sem marca e a conclusao entra no historico`() {
        assertEquals(setOf(318, 353, 585, 656, 693, 727), deSituacao.map { it.contrato }.toSet())
        deSituacao.forEach { item ->
            cenario(item.id)
            assertEquals(AndamentoCorrecao.PENDENTE, andamento(item), item.id)
            atual[item.id] = Foto(statusContrato = "cancelado")
            assertEquals(AndamentoCorrecao.SEM_MARCA, andamento(item), item.id)
            verify(eventos, never()).save(argThat { Code == item.codigoConclusao })

            atual[item.id] = Foto(statusContrato = item.statusNovo)
            assertEquals(AndamentoCorrecao.CONCLUIDA, andamento(item), item.id)
            verify(eventos).save(argThat { Code == item.codigoConclusao })

            // gravada a conclusao, o movimento normal nao prende o contrato de novo nem grava outra linha
            concluidas += item.id
            atual[item.id] = item.esperado
            assertEquals(AndamentoCorrecao.CONCLUIDA, andamento(item), item.id)
            verify(eventos).save(argThat { Code == item.codigoConclusao })
        }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `situacao acertada pela rotina devolve o contrato, menos o que espera decisao`() {
        cenario("C12-353")
        assertEquals(deSituacao.map { it.contrato }.toSet(), foraDasRotinas(catalogo))
        deSituacao.forEach { atual[it.id] = Foto(statusContrato = it.statusNovo) }
        assertEquals(setOf(585), foraDasRotinas(catalogo))
        concluidas += catalogo.itens.map { it.id }
        assertEquals(setOf(585), foraDasRotinas(catalogo))
    }

    /** Baixa pelo "Pendentes de Baixa" e devolucao pelo "Devolver adiantamento": o contrato ficava fora das rotinas para sempre. */
    @Test
    fun `correcao terminada fora da tela e concluida por qualquer caminho, com autor Sistema`() {
        val baixas = catalogo.itens.filter { it.classe == ClasseCorrecao.AJUSTE_SPREAD }
        val devolucao = catalogo.buscar("A4-5838")!!
        assertEquals(29, baixas.size)
        (baixas + devolucao).forEach { item ->
            cenario(item.id)
            fun conclusao(esperadas: Int, caminho: String) {
                verify(eventos, times(esperadas).description("${item.id} $caminho")).save(argThat { Code == item.codigoConclusao && U_Usuario == "sistema" &&
                    "sem usar a tela" in U_Detalhe!! })
                clearInvocations(eventos); historicoSap.clear()
            }
            assertEquals(AndamentoCorrecao.PENDENTE, andamento(item), item.id)
            service().previa()
            conclusao(0, "antes")
            atual[item.id] = if (item == devolucao) Foto() else spreadPronto(item)
            assertEquals(AndamentoCorrecao.CONCLUIDA, andamento(item), item.id)
            conclusao(1, "rotina")
            assertEquals(SituacaoCorrecao.APLICADA, situacao(item.id).situacao)
            conclusao(1, "previa")
            assertTrue(service().concluida(item.id))
            conclusao(1, "aplicar, conferencia do controller")
            service().aplicar(item.id, admin)
            conclusao(1, "aplicar")
            concluidas += item.id
            service().previa(); service().aplicar(item.id, admin); andamento(item)
            conclusao(0, "depois de gravada")
        }
        verifyNoInteractions(spread)
        verify(batch, never()).run(any<BatchList>())
    }

    /** So na memoria a liberacao se perdia ao reiniciar: o movimento normal muda o SAP e a correcao pareceria mexida a mao. */
    @Test
    fun `sem a conclusao confirmada no historico o contrato nao volta para as rotinas`() {
        val item = cenario("C12-353")
        val terminada = Foto(statusContrato = item.statusNovo)
        atual[item.id] = terminada
        listOf(IllegalStateException("timeout"), IllegalStateException("400 invalid table")).forEach { falha ->
            whenever(eventos.save(any())).doThrow(falha)
            assertEquals(AndamentoCorrecao.PENDENTE, andamento(item))
            assertTrue(353 in foraDasRotinas(catalogo))
        }
        // aceita sem aparecer na leitura: tambem nao libera
        whenever(eventos.save(any())).doReturn(OData())
        assertEquals(AndamentoCorrecao.PENDENTE, andamento(item))

        // outra instancia gravou entre a leitura e a gravacao: o Code repetido e sucesso
        whenever(eventos.save(any())).doAnswer { historicoSap += item.codigoConclusao; throw IllegalStateException("(ODBC -2035)") }
        assertEquals(AndamentoCorrecao.CONCLUIDA, andamento(item))
        atual[item.id] = Foto(statusContrato = "cancelado")
        assertFalse(353 in foraDasRotinas(catalogo), "reiniciado, depois do movimento normal")
    }

    @Test
    fun `a conclusao e gravada na hora e, com o SAP lento, o resto fica para a proxima leitura`() {
        historico.executor = java.util.concurrent.Executor { }
        cenario("C12-353")
        deSituacao.forEach { atual[it.id] = Foto(statusContrato = it.statusNovo) }
        val service = service().also { it.prazoConclusoes = java.time.Duration.ZERO }
        fun concluidos() = service.andamento(deSituacao).count { it.value == AndamentoCorrecao.CONCLUIDA }
        assertEquals(listOf(1, 2), listOf(concluidos(), concluidos()))
        service.prazoConclusoes = java.time.Duration.ofMinutes(1)
        assertEquals(deSituacao.size, concluidos())
    }

    /** Hoje o contrato tambem espera decisao; aqui sem essa lista, para valer quando sair dela. */
    @Test
    fun `situacao certa nao dispensa as outras correcoes do contrato`() {
        cenario("C12-353")
        val semDecisao = spy(catalogo) { on { excluidos } doReturn emptyList() }
        val mistos = setOf(585)
        deSituacao.forEach { atual[it.id] = Foto(statusContrato = it.statusNovo) }
        assertEquals(mistos, foraDasRotinas(semDecisao))

        // resolvida no SAP sem a tela, a outra correcao continua exigindo a marca
        val outras = catalogo.itens.filter { it.contrato in mistos && it !in deSituacao }
        assertEquals(setOf("C1-73782"), outras.map { it.id }.toSet())
        outras.forEach { atual[it.id] = fechada(it) }
        assertEquals(mistos, foraDasRotinas(semDecisao))

        concluidas += outras.map { it.id }
        assertEquals(emptySet<Int>(), foraDasRotinas(semDecisao))
    }

    private fun foraDasRotinas(lista: CatalogoCorrecoes) = ContratosEmCorrecao(lista, service(), mock()).let { l ->
        deSituacao.map { it.contrato }.filter(l::contemContrato).toSet() }

    @Test
    fun `correcao avulsa com duas notas referenciadas nao monta lancamentos nem vincula`() {
        conferirRecusaAvulsa(
            listOf(101, 102).map { mapOf("RefObjType" to "rot_SalesInvoice", "RefDocEntr" to it) },
            "A devolução 21 tem mais de uma nota de saída. Faça uma devolução para cada nota.",
        )
    }

    @ParameterizedTest
    @ValueSource(strings = [
        """[{"RefObjType":"unrecognized","RefDocEntr":102}]""",
        """[{"RefObjType":999,"RefDocEntr":102}]""",
        "[null]",
        """{"RefObjType":"rot_SalesOrder","RefDocEntr":102}""",
        """[{"RefObjType":"rot_SalesInvoice","RefDocEntr":{}}]""",
    ])
    fun `correcao avulsa com referencias invalidas nao grava`(referencias: String) {
        conferirRecusaAvulsa(OData().mapper.readTree(referencias),
            "Não foi possível conferir as referências da devolução 21 no SAP")
    }

    private fun conferirRecusaAvulsa(referencias: Any, mensagem: String) {
        val total = BigDecimal.TEN
        val zero = BigDecimal.ZERO
        val nota = DocumentoFoto("NOTA", 101, "11", 1001, total, contrato = 7, marca = "0")
        val devolucao = DocumentoFoto("ORIN", 201, "21", 2001, total)
        val vfet = DocumentoFoto("VFET", 3001, nota.docNum, 3001, total)
        val foto = Foto(listOf(nota, devolucao, vfet), listOf(
            PartidaFoto(vfet.transId, 0, "CLIENTE", true, zero, total, zero, total),
            PartidaFoto(vfet.transId, 1, "REDUTORA", true, total, zero, total, zero),
        ))
        val item = cenario(CorrecaoPendencia("avulsa-teste", ClasseCorrecao.DEVOLUCAO_AVULSA, 7, total, foto), true)
        val lista = mock<CatalogoCorrecoes>()
        whenever(lista.buscar(item.id)).thenReturn(item)
        whenever(devolucoes.getById(devolucao.docEntry)).thenReturn(odata(mapOf(
            "CardCode" to "CLIENTE", "BPL_IDAssignedToInvoice" to "4", "DocNum" to devolucao.docNum,
            "DocumentReferences" to referencias,
        )))

        val erro = assertThrows<CorrecaoDivergenteException> { service(lista = lista).aplicar(item.id, admin) }
        assertEquals("$mensagem Nada foi gravado.", erro.message)
        nadaGravado()
    }

    @Test
    fun `estorno da correcao concilia cliente e redutora com a reclassificacao`() {
        val item = cenario("C8-68403")
        val devolucao = item.esperado.documentos("ORIN").single()
        whenever(devolucoes.getById(devolucao.docEntry)).thenReturn(odata(mapOf("CardCode" to "CLIENTE",
            "BPL_IDAssignedToInvoice" to "4", "DocumentReferences" to emptyList<Any>())))
        val vfet = item.esperado.documentos("VFET").single().transId
        fun perna(linha: Int, conta: String, d: String, c: String) = PartidaFoto(77, linha, conta, true, d.toBigDecimal(), c.toBigDecimal(), d.toBigDecimal(), c.toBigDecimal())
        val marca = MarcaCorrecao(true, listOf(77))
        whenever(consulta.marcas(any())).doAnswer { mapOf(item.id to if (item.id in gravada) marca else MarcaCorrecao(false, emptyList())) }
        whenever(batch.run(any<BatchList>())).doAnswer {
            lotes += it.getArgument<BatchList>(0); gravada += item.id
            atual[item.id] = if (lotes.size == 1) item.esperado.copy(partidas = item.esperado.partidas +
                listOf(perna(0, "2.1.2.001.00004", "0", "3000"), perna(1, "1.1.2.001.00001", "3000", "0"))) else fechada(item)
            emptyList<BatchResponse>()
        }
        service().aplicar(item.id, admin)
        val pares = lotes[1].map { it.payload as InternalReconciliations }.map { r -> r.internalReconciliationOpenTransRows!!
            .associate { it.creditOrDebit to it.transId } }
        assertEquals(setOf(mapOf("codCredit" to 77, "codDebit" to vfet), mapOf("codCredit" to vfet, "codDebit" to 77)), pares.toSet())
    }

    @Test
    fun `adiantamento pago com centavo a menos recebe a perda e e conciliado com ela`() {
        val item = cenario("A3-4605")
        val adiantamento = item.esperado.documentos("ODPI").single()
        whenever(adiantamentos.getById(adiantamento.docEntry)).doReturn(odata(
            br.andrew.sap.model.sap.documents.DownPayment("CLIENTE", null, listOf(), "4").also {
                it.docEntry = adiantamento.docEntry; it.docNum = adiantamento.docNum; it.U_venda_futura = item.contrato }))
        whenever(consulta.marcas(any())).doAnswer { mapOf(item.id to MarcaCorrecao(item.id in gravada, if (item.id in gravada) listOf(77) else emptyList())) }
        val centavo = BigDecimal("0.01")
        whenever(batch.run(any<BatchList>())).doAnswer {
            lotes += it.getArgument<BatchList>(0); gravada += item.id
            atual[item.id] = if (lotes.size == 1) item.esperado.copy(partidas = item.esperado.partidas +
                PartidaFoto(77, 1, "1.1.2.001.00001", true, BigDecimal.ZERO, centavo, BigDecimal.ZERO, centavo)) else fechada(item)
            emptyList<BatchResponse>()
        }
        service().aplicar(item.id, admin)

        assertEquals(2, lotes.size)
        val linhas = lotes[0].map { it.payload }.filterIsInstance<JournalEntry>().single().journalEntryLines
        assertEquals(listOf("5.1.1.010.00003" to 0.01, "1.1.2.001.00001" to 0.0), linhas.map { it.AccountCode to it.debit })
        assertEquals(listOf("501" to "50100401"), linhas.take(1).map { it.costingCode to it.costingCode2 })
        assertEquals("CLIENTE", linhas[1].ShortName)
        assertTrue(lotes[0].last().payload is EventoContrato)
        val pares = (lotes[1].single().payload as InternalReconciliations).internalReconciliationOpenTransRows!!
        assertEquals(mapOf("codDebit" to adiantamento.transId, "codCredit" to 77), pares.associate { it.creditOrDebit to it.transId })
        assertEquals(listOf(0.01, 0.01), pares.map { it.reconcileAmount })
    }

    /** SAP depois do lote da entrega cancelada: a apropriacao saiu e a reclassificacao e o estorno (77) estao em aberto. */
    private fun entregaCanceladaNoMeio(item: CorrecaoPendencia): Foto {
        val v = item.valor
        val zero = BigDecimal.ZERO
        val vfec = item.esperado.documentos("VFEC").single().transId
        return fechada(item).let { f -> f.copy(documentos = f.documentos + item.esperado.documentos("VFEC"), partidas = f.partidas.map {
            if (it.transId == vfec) it.copy(abertoDebito = it.debito, abertoCredito = it.credito, conciliacoes = emptyList()) else it } +
            PartidaFoto(77, 0, "1.1.2.001.00001", true, v, zero, v, zero) + PartidaFoto(77, 1, "2.1.2.001.00004", true, zero, v, zero, v)) }
    }

    @Test
    fun `entrega cancelada para no meio e a nova tentativa so concilia`() {
        val item = cenario("C15-67230")
        whenever(consulta.marcas(any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0).associate {
            it.id to MarcaCorrecao(it.id in gravada, if (it.id in gravada) listOf(77) else emptyList(), it.codigoConclusao in historicoSap) } }
        var conciliacaoFora = true
        whenever(batch.run(any<BatchList>())).doAnswer {
            val lote = it.getArgument<BatchList>(0)
            if (lote.any { o -> o.payload is InternalReconciliations }) {
                if (conciliacaoFora) throw IllegalStateException("SAP fora")
                atual[item.id] = fechada(item)
            } else { gravada += item.id; atual[item.id] = entregaCanceladaNoMeio(item) }
            lotes += lote
            emptyList<BatchResponse>()
        }
        assertEquals("GRAVADO_PARCIAL", assertThrows<CorrecaoIncompletaException> { service().aplicar(item.id, admin) }.codigo)
        assertEquals(4, lotes.single().size, "conciliacao, apropriacao, estorno e marca, num lote so")
        val estorno = lotes.single().map { it.payload }.filterIsInstance<JournalEntry>().single()
        assertEquals(listOf("AROU", "67230", "CORRECAO-C15-67230-C322", "2026-12-22", "2026-12-22", "2026-12-22"),
            listOf(estorno.TransactionCode, estorno.Reference, estorno.Reference2, estorno.ReferenceDate, estorno.taxDate, estorno.DueDate))
        assertTrue(estorno.journalEntryLines.all { it.ShortName == "CLIENTE" })
        assertEquals(SituacaoCorrecao.INCOMPLETA, situacao(item.id).situacao)

        conciliacaoFora = false
        service().aplicar(item.id, admin)
        assertEquals(2, lotes.size)
        val vfec = item.esperado.documentos("VFEC").single().transId
        assertEquals(setOf(mapOf("codCredit" to vfec, "codDebit" to 77), mapOf("codCredit" to 77, "codDebit" to vfec)),
            lotes[1].map { it.payload }.filterIsInstance<InternalReconciliations>().map { r -> r.internalReconciliationOpenTransRows!!.associate { it.creditOrDebit to it.transId } }.toSet())
        lotes[1].map { it.payload }.filterIsInstance<UpdateTransactionCode>().single()
            .let { assertEquals("$vfec" to TransactionCodeTypes.AROU, it.getId() to it.TransactionCode, "o VFEC sai no mesmo lote") }
        assertTrue(service().concluida(item.id))

        service().aplicar(item.id, admin)
        assertEquals(2, lotes.size, "terminada: a terceira vez nao grava nada")
    }

    /** O aviso diario de NF cancelada lista todo VFEC ativo: saldo zero sozinho nao termina a correcao. */
    @Test
    fun `entrega cancelada com o VFEC ainda ativo nao esta terminada`() {
        val item = cenario("C15-67230")
        val vfec = item.esperado.documentos("VFEC").single()
        gravada += item.id
        atual[item.id] = fechada(item).let { it.copy(documentos = it.documentos + vfec) }
        situacao(item.id).let {
            assertEquals(SituacaoCorrecao.INCOMPLETA, it.situacao)
            assertTrue(it.divergencias.any { d -> "${vfec.transId}" in d && "VFEC" in d }, "${it.divergencias}")
        }
    }

    /** Sem a apropriacao ativa, a consulta devolve o VFEC de mes bloqueado como VFET (odbc/trecho/codigo-reclassificacao.sql). */
    @Test
    fun `entrega cancelada em mes bloqueado so concilia, sem trocar o codigo, e termina`() {
        val item = cenario("C15-67230")
        fun emMesBloqueado(f: Foto) = f.copy(documentos = f.documentos.filter { it.tipo != "VFEC" } + item.esperado.documentos("VFEC").map { it.copy(tipo = "VFET") })
        whenever(consulta.marcas(any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0).associate {
            it.id to MarcaCorrecao(it.id in gravada, if (it.id in gravada) listOf(77) else emptyList(), it.codigoConclusao in historicoSap) } }
        whenever(batch.run(any<BatchList>())).doAnswer {
            lotes += it.getArgument<BatchList>(0); gravada += item.id
            atual[item.id] = emMesBloqueado(if (lotes.size == 1) entregaCanceladaNoMeio(item) else fechada(item)); emptyList<BatchResponse>()
        }
        service().aplicar(item.id, admin)
        assertTrue(lotes[1].all { it.payload is InternalReconciliations } && lotes.size == 2)
        assertEquals(SituacaoCorrecao.APLICADA, situacao(item.id).situacao)
    }

    @Test
    fun `entrega cancelada com a reclassificacao ja estornada so cancela a apropriacao`() {
        val item = cenario("C15-75975")
        whenever(batch.run(any<BatchList>())).doAnswer { lotes += it.getArgument<BatchList>(0); gravada += item.id; atual[item.id] = fechada(item); emptyList<BatchResponse>() }
        assertEquals("NF 75975", situacao(item.id).documento)
        service().aplicar(item.id, admin)
        assertEquals(2, lotes.single().size, "a apropriacao e a marca")
        assertEquals(AcoesDevolucaoServiceLayer.corpoCancelarNota(276307, "2026-12-22"), lotes.single().first().payload)
        assertEquals(SituacaoCorrecao.APLICADA, situacao(item.id).situacao)
    }

    @Test
    fun `entrega cancelada que mudou no SAP e recusada sem gravar`() {
        val item = cenario("C15-75975")
        // alguem cancelou a apropriacao, ou usou o credito dela, depois do levantamento
        listOf(fechada(item), item.esperado.copy(partidas = item.esperado.partidas.map { it.copy(abertoCredito = BigDecimal.ZERO) })).forEach {
            atual[item.id] = it
            assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
        }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `reclassificacao de entrega cancelada fecha com ela mesma, num lote so`() {
        val item = cenario("C16-67842")
        whenever(batch.run(any<BatchList>())).doAnswer { lotes += it.getArgument<BatchList>(0); gravada += item.id; atual[item.id] = fechada(item); emptyList<BatchResponse>() }
        service().aplicar(item.id, admin)
        assertEquals(2, lotes.single().size, "a conciliacao e a marca")
        val conciliacao = lotes.single().map { it.payload }.filterIsInstance<InternalReconciliations>().single()
        assertEquals("coaCard", conciliacao.cardOrAccount)
        assertEquals(setOf(Triple("codCredit", 1378484, 0), Triple("codDebit", 1378484, 1)),
            conciliacao.internalReconciliationOpenTransRows!!.map { Triple(it.creditOrDebit, it.transId, it.transRowId) }.toSet())
        assertTrue(conciliacao.internalReconciliationOpenTransRows!!.all { it.reconcileAmount == 22500.0 && it.shortName == "CLIENTE" })
        assertTrue(service().concluida(item.id))
        service().aplicar(item.id, admin)
        assertEquals(1, lotes.size)
    }

    @Test
    fun `historico indisponivel vira impedimento na previa e impede aplicar`() {
        cenario("C3-60689")
        whenever(consulta.marcas(any())).doThrow(IllegalStateException("invalid table name"))
        assertTrue("AR_CF_EVENTO" in service().previa().impedimento!!)
        assertThrows<IllegalStateException> { service().aplicar("C3-60689", admin) }
        verify(batch, never()).run(any<BatchList>())
    }

    /** Visto em HMG em 2026-12-22: "Property 'code' of 'AR_CF_EVENTO' is invalid" desfazia o lote inteiro. */
    @Test
    fun `evento vai ao SAP com os nomes dos campos`() {
        val evento = EventoContrato("CORRECAO-X-C1", "CORRECAO_APLICADA", 1, "CORRECAO_APLICADA")
        val esperado = setOf("Code", "Name", "U_Contrato", "U_Tipo")
        listOf(br.andrew.sap.infrastructure.json.JacksonMappers.kotlin(), OData().mapper).forEach { mapper ->
            val json = mapper.writeValueAsString(evento)
            assertEquals(esperado, mapper.readValue(json, Map::class.java).keys)
            assertEquals(evento, mapper.readValue(json, EventoContrato::class.java))
        }
    }

    @Test
    fun `so admin ve e aplica`() {
        val decisoes = mock<DecisaoContratoNoPrazo>()
        val controller = CorrecaoPendenciaController(mock(), mock(), decisoes)
        val vendedor = User("2", "Outro", UserOriginEnum.SalePerson, "o", "", "", listOf(), listOf("vendedor", "vendedor_admin"))
        listOf<() -> Any>({ controller.previa(vendedor) }, { controller.aplicar("C3-60689", vendedor) }, { controller.operacao("C3-60689", vendedor) },
            { controller.contratosExcluidos(vendedor) }, { controller.liberar(177, PedidoLiberacaoContrato("Devolver ao cliente"), vendedor) },
            { controller.operacaoDecisao(177, "x", vendedor) })
            .forEach { assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { it() }.statusCode) }
        verifyNoInteractions(decisoes)
    }

    @Test
    fun `consulta remonta a foto esperada a partir das linhas do SAP`() {
        val item = catalogo.buscar("C3-60689")!!
        val odbc = mock<OdbcClient> {
            on { consultar(argThat { contains("devolucao AS") }, any(), any()) } doReturn QueryResponse(rows = item.esperado.documentos.map {
                mapOf("Tipo" to it.tipo, "Dono" to item.notas.single(), "DocEntry" to it.docEntry, "DocNum" to it.docNum,
                    "TransId" to it.transId, "Valor" to it.valor, "Contrato" to it.contrato, "Marca" to it.marca) })
            on { consultar(argThat { contains("STRING_AGG") }, any(), any()) } doReturn QueryResponse(rows = item.esperado.partidas.flatMap { p ->
                p.conciliacoes.ifEmpty { listOf(null) }.map { n -> val c = item.esperado.conciliacoes.singleOrNull { it.numero == n }
                    mapOf("TransId" to p.transId, "Linha" to p.linha, "Conta" to p.conta, "Parceiro" to if (p.parceiro) "S" else "N",
                        "Debito" to p.debito, "Credito" to p.credito, "AbertoDebito" to p.abertoDebito, "AbertoCredito" to p.abertoCredito,
                        "Conciliacao" to n, "TipoConciliacao" to c?.tipo, "Membros" to c?.partidas?.joinToString(",")) } })
        }
        val foto = CorrecaoPendenciaConsulta(odbc, "2.1.2.001.00004", "2.1.2.001.00001", "FIN0000002").fotos(listOf(item)).getValue(item.id)
        assertEquals(emptyList<String>(), item.esperado.diferencas(foto))
        assertEquals(6, foto.partidas.size)
    }

    @Test
    fun `lancamento que so aparece no SAP tambem tem as partidas lidas`() {
        val item = catalogo.buscar("C3-60689")!!
        val pedidos = java.util.concurrent.CopyOnWriteArrayList<List<Int>>()
        val odbc = mock<OdbcClient> {
            on { consultar(argThat { contains("devolucao AS") }, any(), any()) } doReturn QueryResponse(rows = listOf(
                mapOf("Tipo" to "VFDV", "Dono" to item.notas.single(), "DocEntry" to 1, "DocNum" to "1", "TransId" to 999, "Valor" to 10, "Contrato" to 131)))
            on { consultar(argThat { contains("STRING_AGG") }, any(), any()) } doAnswer { c ->
                @Suppress("UNCHECKED_CAST") val ids = c.getArgument<Map<String, Any?>>(1)["ids"] as List<Int>
                pedidos += ids
                QueryResponse(rows = ids.map { mapOf("TransId" to it, "Linha" to 0, "Conta" to "2.1", "Parceiro" to "S", "Debito" to 1, "Credito" to 0,
                    "AbertoDebito" to 1, "AbertoCredito" to 0) })
            }
        }
        val consulta = CorrecaoPendenciaConsulta(odbc, "2.1.2.001.00004", "2.1.2.001.00001", "FIN0000002")
        val foto = consulta.fotos(listOf(item), mapOf(item.id to MarcaCorrecao(true, listOf(888)))).getValue(item.id)
        val esperados = item.esperado.documentos.filter { it.temPartidas }.map { it.transId }.toSet()
        assertEquals(esperados + setOf(888, 999), foto.partidas.map { it.transId }.toSet())
        assertEquals(setOf(esperados + 888, setOf(999)), pedidos.map { it.toSet() }.toSet())

        whenever(odbc.consultar(argThat { contains("STRING_AGG") }, any(), any())).doThrow(IllegalStateException("odbc fora"))
        assertEquals("odbc fora", assertThrows<IllegalStateException> { consulta.fotos(listOf(item)) }.message)
    }

    @Test
    fun `mes bloqueado aplica a correcao sem trocar o codigo, e a previa nao promete a troca`() {
        val item = cenario("C3-60689")
        val troca = PlanejadorCorrecao.planejar(item).operacoes.filterIsInstance<OperacaoCorrecao.MudarCodigo>().single()
        fun passos() = service().previa().itens.single { it.id == "C3-60689" }.passos
        assertTrue(troca.texto in passos())
        whenever(consulta.mesesBloqueados(any())).doReturn(setOf(troca.transId))
        assertTrue(troca.texto !in passos())
        service().aplicar("C3-60689", admin)
        assertEquals(4, lotes.single().size)
        assertTrue(lotes.single().none { it.payload is br.andrew.sap.model.transaction.UpdateTransactionCode })
    }

    @Test
    fun `reclassificacao repetida de mes bloqueado e recusada antes de gravar`() {
        val item = catalogo.itens.first { it.classe == ClasseCorrecao.APROPRIACAO_DUPLICADA }
        cenario(item.id)
        whenever(consulta.mesesBloqueados(any())).doAnswer { it.getArgument<Collection<Int>>(0).toSet() }
        val erro = assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
        assertTrue("mês bloqueado" in erro.message!! && "nada foi gravado" in erro.message!!, erro.message)
        assertTrue(lotes.isEmpty())
        assertEquals(SituacaoCorrecao.DIVERGENTE, service().previa().itens.single { it.id == item.id }.situacao)
    }
}
