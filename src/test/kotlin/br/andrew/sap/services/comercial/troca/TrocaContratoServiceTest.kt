package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.batch.respostaMultipartSap

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.AdditionalExpenses
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.ItemTroca
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.model.self.vendafutura.PreviaEsperada
import br.andrew.sap.model.sistema.Comissao
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.AdiantamentoContrato
import br.andrew.sap.services.comercial.AdiantamentoContratoService
import br.andrew.sap.services.comercial.CondicaoPagamentoContratoService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.pricing.ComissaoService
import br.andrew.sap.services.pricing.LimiteDescontoService
import br.andrew.sap.services.security.TravaOtpService
import br.andrew.sap.services.security.liberacao.InMemoryLiberacaoStore
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import br.andrew.sap.services.security.liberacao.LiberacaoNecessariaException
import br.andrew.sap.services.security.liberacao.RegraLiberacaoContrato
import br.andrew.sap.services.security.liberacao.Solicitante
import br.andrew.sap.services.stock.ItemsService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.domain.PageImpl
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class TrocaContratoServiceTest {

    private val contratoService = mock<ContratoVendaFuturaService>()
    private val orderService = mock<OrdersService>()
    private val invoiceService = mock<InvoiceService>()
    private val creditNotesService = mock<CreditNotesService>()
    private val itemService = mock<ItemsService>()
    private val comissaoService = mock<ComissaoService>()
    private val freteService = mock<FreteContratoService>()
    private val condicao = mock<CondicaoPagamentoContratoService>()
    private val adiantamentos = mock<DownPaymentService>()
    private val classificacao = mock<AdiantamentoContratoService>()
    private val batch = mock<BatchService>()
    private val prazos = mock<br.andrew.sap.services.comercial.PrazoPagamentoService>()
    private val originais = mock<VencimentosOriginaisService>()
    private val registroDesconto = mock<br.andrew.sap.services.pricing.LiberacaoDescontoService>()
    private val reservasRetirada = mock<ReservasRetiradaVendaFutura>()
    private val saldoContrato = mock<br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService>()
    /** Entrega liquida que o saldo do contrato informa, por item. */
    private val entregueNoSaldo = mutableMapOf<String, String>()
    private val boletosBanco = mock<br.andrew.sap.services.comercial.StatusBoletoAdiantamentoService>()
    private val otp = TravaOtpService("segredo", 120, 6)
    private val store = InMemoryLiberacaoStore()
    private val liberacao = LiberacaoContratoService(store, otp, mock<TelegramRequestService>(), 30, 5, 5, 10, 60)
    private val trava = TravaContratoVendaFutura(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java), true)
    private val service = TrocaContratoService(contratoService, orderService, invoiceService, creditNotesService, itemService,
        comissaoService, freteService, condicao, adiantamentos, classificacao, liberacao, trava, batch,
        DescontoTrocaService(LimiteDescontoService(comissaoService, prazos)), registroDesconto, originais, reservasRetirada).also {
        it.clock = Clock.fixed(Instant.parse("2026-12-16T15:00:00Z"), ZoneId.of("America/Porto_Velho"))
        it.boletosBanco = boletosBanco
        it.saldoContrato = saldoContrato
    }
    private val vendedor = Solicitante("V1", "Vendedor", login = "login.vendedor")

    @Test fun `contrato a espera de decisao mostra o motivo na previa e recusa a troca sem gravar`() {
        carrega(contrato(frete = 0.0, tipo = "RETIRADA"))
        val bloqueio = mock<br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato>()
        val mensagem = br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato.MENSAGEM
        whenever(bloqueio.motivo(658)).thenReturn(mensagem)
        whenever(bloqueio.exigirLiberado(658)).thenThrow(br.andrew.sap.services.comercial.SituacaoRecusadaException(mensagem))
        service.bloqueioDecisao = bloqueio
        val pedido = PedidoTroca("658", listOf(), listOf(produto(10.0)))
        assertEquals(listOf("$mensagem."), service.previa(pedido, vendedor).erros)
        assertEquals(mensagem, assertThrows<IllegalStateException> { service.executar(pedido, vendedor) }.message)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test fun `contrato com a situacao mantida por decisao diz isso na troca, e o cancelado segue com a mensagem comum`() {
        val status = mock<br.andrew.sap.services.comercial.StatusContratoVendaFuturaService>()
        whenever(status.mantido(658)).thenReturn(true)
        service.saldoContrato = br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService(mock(), status, mock())
        val pedido = PedidoTroca("658", listOf(), listOf(produto(10.0)))
        fun erros(situacao: br.andrew.sap.model.self.vendafutura.Status): List<String> {
            whenever(contratoService.getById("658")).doReturn(OData(linkedMapOf("value" to
                OData().mapper.writeValueAsString(contrato(frete = 0.0, tipo = "RETIRADA").also { it.U_status = situacao }))))
            return service.previa(pedido, vendedor).erros
        }
        val mantida = "A situação deste contrato (concluído) foi mantida por decisão, e a troca não está disponível para ele."
        erros(br.andrew.sap.model.self.vendafutura.Status.concluido).let {
            assertTrue(mantida in it, it.toString())
            assertTrue(it.none { erro -> "Só contrato aberto" in erro }, it.toString())
        }
        erros(br.andrew.sap.model.self.vendafutura.Status.cancelado).let {
            assertTrue(it.any { erro -> "Só contrato aberto pode ser trocado" in erro }, it.toString())
        }
    }

    @Test fun `troca exige boleto cancelado e falha fechada quando banco indisponivel`() {
        val selecionado = listOf(BoletoTroca(1, 1, BigDecimal.TEN, null))
        for (status in listOf("Aberto", "Pago", null)) {
            whenever(boletosBanco.consultar(1, 2)).thenReturn(listOf(br.andrew.sap.services.comercial.StatusBoletoAdiantamento("123", status)))
            assertThrows<IllegalStateException> { service.conferirPagamentoNoBanco(contrato(), selecionado) }
        }
        whenever(boletosBanco.consultar(1, 2)).thenThrow(IllegalStateException("indisponivel"))
        assertThrows<IllegalStateException> { service.conferirPagamentoNoBanco(contrato(), selecionado) }
        org.mockito.kotlin.doReturn(listOf(br.andrew.sap.services.comercial.StatusBoletoAdiantamento("123", " Cancelado "))).whenever(boletosBanco).consultar(1, 2)
        service.conferirPagamentoNoBanco(contrato(), selecionado)
    }

    init {
        whenever(originais.consultar(any())).thenAnswer { call ->
            call.getArgument<List<Int>>(0).associateWith { id ->
                VencimentosOriginaisService.DocumentoHana(id, "C0001", BigDecimal("100.00"), LocalDate.of(2027, 1, 15), 2, null)
            }
        }
        whenever(orderService.getByContrato(any<Contrato>(), any())).doReturn(PageImpl(listOf()))
        whenever(invoiceService.getAll(any<Class<Document>>(), any())).doReturn(listOf())
        whenever(creditNotesService.getAll(any<Class<Document>>(), any())).doReturn(listOf())
        whenever(comissaoService.getByIdTabela(any())).doReturn(Comissao("1", 5.0).also { it.U_desconto = 12.0 })
        whenever(itemService.getPriceBase(any<String>(), any())).doReturn(53.0)
        whenever(classificacao.classificar(any())).doReturn(listOf())
        whenever(adiantamentos.adiantamentosVendaFuturaWithoutSave(any(), any(), anyOrNull())).thenAnswer {
            val p = it.getArgument<br.andrew.sap.model.payment.PaymentDueDates>(1)
            Document("C0001", p.dueDate.toString(), listOf(Product("ADT", p.value.toString(), "1", 0)), "2")
        }
        whenever(adiantamentos.devolucaoAdiantamentoVendaFutura(any())).thenAnswer {
            br.andrew.sap.model.sap.documents.CreditNotes(it.getArgument<Document>(0))
        }
        whenever(freteService.freteUnitario(any(), any(), any())).thenAnswer {
            FreteTabela("FABRICA", 36, 322.0, 200, 6.35, 1.0, it.getArgument(2), 50, BigDecimal("21.4470"))
        }
    }

    private fun contrato(qtd: Double = 400.0, frete: Double = 2880.0, tipo: String? = "ENTREGA") =
        Contrato(79769, "C0001", mutableListOf(Item("A", "Racao", 52.91, qtd, 53.0, 0.0, 1.0, "SC").also { it.LineId = 0 }),
            1, "Cliente", 2, frete).also {
            it.DocEntry = 658
            it.U_Localidade = 36
            it.U_tipoFrete = tipo
            it.U_condicaoPagamento = 1
        }

    private fun carrega(c: Contrato) {
        whenever(contratoService.getById("658")).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(c))))
        val contratado = c.itens.groupBy { it.U_itemCode }.mapValues { (_, l) -> BigDecimal(l.sumOf { it.U_quantity }.toString()) }
        whenever(saldoContrato.itens(658)).thenAnswer { contratado.map { (item, qtd) ->
            br.andrew.sap.services.comercial.SaldoItemContrato(item, qtd, BigDecimal(entregueNoSaldo[item] ?: "0"), BigDecimal.ZERO) } }
    }

    private fun produto(qtd: Double, desconto: Double = 0.0) = Product("B", qtd.toString(), "53.0", 0).also {
        it.ItemDescription = "Racao B"; it.MeasureUnit = "SC"; it.PriceList = 1
        it.U_preco_negociado = 53.0; it.DiscountPercent = desconto
    }

    private fun boleto(docEntry: Int, total: String, venc: String, pago: String = "0") =
        AdiantamentoContrato(docEntry, docEntry, venc, BigDecimal(total), "N", "O", BigDecimal(pago), BigDecimal.ZERO, 0)

    private fun nonce(regra: RegraLiberacaoContrato, vencimento: LocalDate? = null, frete: String = "1.00",
                      limite: Double = 20.0): String {
        val janela = otp.janelaAtual(liberacao.clock.instant().epochSecond)
        liberacao.registrarEmissao(regra, 658, janela, Solicitante("L", "Liberador", login = "login.liberador"),
            limite = limite.takeIf { regra == RegraLiberacaoContrato.DESCONTO_CONTRATO }, vencimento = vencimento,
            frete = BigDecimal(frete).takeIf { regra == RegraLiberacaoContrato.FRETE_TROCA })
        return liberacao.trocarCodigo(658, regra.name, otp.gerar(regra.name, janela, "658"), vendedor).nonce
    }

    /** O que a tela faz: pede a previa e confirma com a impressao digital dela. */
    private fun confirmado(p: PedidoTroca, s: TrocaContratoService = service): PedidoTroca {
        val previa = s.previa(p, vendedor)
        return PedidoTroca(p.docEntry, p.itemSaida, p.itemRecebido, p.liberacoes, p.freteManualPorUnidade,
            PreviaEsperada(previa.diferencaTotal, previa.freteNovo, previa.assinatura))
    }

    @Test
    fun `cotacao ou autorizacao pendente impede troca`() {
        carrega(contrato())
        whenever(reservasRetirada.existem(658)).thenReturn(true)
        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91))), vendedor)
        assertFalse(previa.podeConfirmar)
        assertTrue(previa.erros.any { it.contains("retirada pendente") })
    }

    @Test
    fun `remocao da linha escolhida nao transborda para outra linha`() {
        val c = contrato(qtd = 5.0)
        c.itens.add(Item("A", "Racao", 80.0, 10.0, 80.0, 0.0, 1.0, "SC").also { it.LineId = 1 })
        carrega(c)
        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 7.0, 52.91, 0))), vendedor)
        assertFalse(previa.podeConfirmar)
        assertTrue(previa.erros.any { it.contains("linha 0") }, previa.erros.toString())
    }

    @Test
    fun `remocoes de linhas distintas usam suas proprias quantidades`() {
        val c = contrato(qtd = 5.0)
        c.itens.add(Item("A", "Racao", 80.0, 10.0, 80.0, 0.0, 1.0, "SC").also { it.LineId = 1 })
        c.troca(PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91, 0), ItemTroca("A", 2.0, 80.0, 1))), itemService, comissaoService)
        assertEquals(4.0, c.itens.single { it.LineId == 0 }.U_quantity)
        assertEquals(8.0, c.itens.single { it.LineId == 1 }.U_quantity)
    }

    @Test
    fun `1 sai e 17 entram - cobra frete so de 16 e o complementar mantem o vencimento do boleto`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6808, "23082.24", "20270126")))

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91)), listOf(produto(17.0))), vendedor)

        assertTrue(previa.erros.isEmpty(), previa.erros.toString())
        assertEquals(0, BigDecimal("16").compareTo(previa.freteAdicionado!!.quantidade))
        assertEquals(BigDecimal("343.15"), previa.diferencaFrete)
        assertEquals(BigDecimal("3223.15"), previa.freteNovo)
        assertEquals(previa.diferencaProdutos.add(previa.diferencaFrete), previa.diferencaTotal)
        assertEquals("2027-01-26", previa.boletosEmitir.single().vencimento)
        assertTrue(previa.podeConfirmar)
        verify(freteService).freteUnitario(2, 36, 416.0)
    }

    @Test
    fun `contrato com todos os adiantamentos pagos - complemento vence pela condicao a partir de hoje, sem liberacao`() {
        carrega(contrato())
        // pago no passado: antes a data de 2026-06 exigia liberacao de inadimplencia e o boleto novo
        // nascia com U_vencimento_original vencido
        whenever(classificacao.classificar(658)).doReturn(listOf(
            AdiantamentoContrato(6808, 6808, "20260610", BigDecimal("23082.24"), "N", "C", BigDecimal("23082.24"), BigDecimal.ZERO, 0)))
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), eq(LocalDate.of(2026, 12, 16)))).thenAnswer {
            listOf(br.andrew.sap.model.payment.PaymentDueDates(it.getArgument<BigDecimal>(1), LocalDate.of(2027, 1, 15)))
        }

        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)

        assertTrue(previa.erros.isEmpty(), previa.erros.toString())
        assertTrue(previa.liberacoesFaltantes.isEmpty(), previa.liberacoesFaltantes.toString())
        assertEquals("2027-01-15", previa.boletosEmitir.single().vencimento)
        assertNull(previa.boletosEmitir.single().vencimentoOriginal)
        assertTrue(previa.podeConfirmar)
    }

    @Test
    fun `complemento com o ultimo adiantamento em aberto ja vencido vence pela condicao, sem liberacao nem vencimento original`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(
            AdiantamentoContrato(6808, 6808, "20260610", BigDecimal("23082.24"), "N", "C", BigDecimal("23082.24"), BigDecimal.ZERO, 0),
            boleto(6900, "500", "20261201")))
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), eq(LocalDate.of(2026, 12, 16)))).thenAnswer {
            listOf(br.andrew.sap.model.payment.PaymentDueDates(it.getArgument<BigDecimal>(1), LocalDate.of(2027, 1, 15)))
        }

        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)

        assertTrue(previa.liberacoesFaltantes.isEmpty(), previa.liberacoesFaltantes.toString())
        assertEquals("2027-01-15", previa.boletosEmitir.single().vencimento)
        assertNull(previa.boletosEmitir.single().vencimentoOriginal)
    }

    @Test
    fun `divida real do contrato continua exigindo a liberacao, mas o complemento nao herda o vencimento`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6900, "500", "20261201")))
        whenever(contratoService.temTituloVencidoNoContrato(any(), eq(658))).doReturn(true)
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any())).thenAnswer {
            listOf(br.andrew.sap.model.payment.PaymentDueDates(it.getArgument<BigDecimal>(1), LocalDate.of(2027, 1, 15)))
        }

        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)

        assertEquals(listOf("INADIMPLENCIA_CONTRATO"), previa.liberacoesFaltantes)
        assertNull(previa.boletosEmitir.single().vencimentoOriginal)
    }

    @Test
    fun `aumento com data digitada na liberacao - um adiantamento so nessa data, gravado e com a liberacao consumida`() {
        val n = nonce(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, LocalDate.of(2027, 2, 10))
        val pedido = PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n))
        // ultimo em aberto vencido (seria a condicao de pagamento) e ultimo em dia (seria a data dele)
        listOf("20261201", "20270110").forEach { ultimo ->
            carrega(contrato())
            whenever(contratoService.temTituloVencidoNoContrato(any(), eq(658))).doReturn(true)
            whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6900, "500", "20261201"), boleto(6901, "500", ultimo)))

            val previa = service.previa(pedido, vendedor)
            assertTrue(previa.podeConfirmar, previa.toString())
            val emitido = previa.boletosEmitir.single()
            assertEquals(listOf(previa.diferencaTotal, "2027-02-10", null), listOf(emitido.valor, emitido.vencimento, emitido.vencimentoOriginal))
            assertTrue(previa.avisos.any { "um só adiantamento" in it && "10/02/2027" in it }, previa.avisos.toString())
            assertTrue(previa.avisos.none { "vence pela condição" in it }, previa.avisos.toString())
            verify(adiantamentos, never()).vencimentosPelaCondicao(any(), any(), any())
        }

        service.executar(confirmado(pedido), vendedor)
        verify(batch).run(any<BatchList>())
        verify(adiantamentos, never()).adiantamentosVendaFuturaWithoutSave(any(), org.mockito.kotlin.argThat { dueDate != LocalDate.of(2027, 2, 10) }, anyOrNull())
        assertTrue(liberacao.disponiveis(658, vendedor.chave, listOf(n)).isEmpty(), "a liberacao foi consumida")
    }

    @Test
    fun `data digitada consome a liberacao mesmo quando nada mais no contrato esta vencido`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6901, "500", "20270110")))
        val n = nonce(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, LocalDate.of(2027, 2, 10))
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n)), vendedor)
        assertEquals(listOf("INADIMPLENCIA_CONTRATO") to "2027-02-10", previa.liberacoesNecessarias to previa.boletosEmitir.single().vencimento)
    }

    @Test
    fun `reducao com o adiantamento devolvido em dia tambem usa a data digitada, e a previa mostra as duas datas`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(contratoService.temTituloVencidoNoContrato(any(), eq(658))).doReturn(true)
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270115")))
        documentosRenegociados(2 to null)
        val n = nonce(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, LocalDate.of(2027, 2, 10))
        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf(), liberacoes = listOf(n)), vendedor)

        assertTrue(previa.podeConfirmar, previa.toString())
        assertEquals("2027-02-10" to null, previa.boletosEmitir.single().let { it.vencimento to it.vencimentoOriginal })
        assertTrue(previa.avisos.any { "10/02/2027" in it && "15/01/2027" in it }, previa.avisos.toString())
    }

    @Test
    fun `sem adiantamento novo a previa diz que a data digitada nao e usada`() {
        carrega(contrato())
        whenever(contratoService.temTituloVencidoNoContrato(any(), eq(658))).doReturn(true)
        whenever(classificacao.classificar(658)).doReturn(listOf())
        val n = nonce(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, LocalDate.of(2027, 2, 10))
        fun avisos(liberacoes: List<String>) =
            service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = liberacoes), vendedor).avisos.filter { "não é usado" in it }
        assertTrue("10/02/2027" in avisos(listOf(n)).single())
        assertTrue(avisos(listOf()).isEmpty())
    }

    @Test
    fun `contrato sem condicao de pagamento para o complemento vira erro da previa, nao 500`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(
            AdiantamentoContrato(6808, 6808, "20260610", BigDecimal("23082.24"), "N", "C", BigDecimal("23082.24"), BigDecimal.ZERO, 0)))
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any()))
            .thenThrow(IllegalStateException("Contrato sem condição de pagamento para calcular o vencimento"))

        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)

        assertTrue(previa.erros.any { it.contains("condição de pagamento") }, previa.erros.toString())
        assertFalse(previa.podeConfirmar)
        assertTrue(previa.boletosEmitir.isEmpty())
    }

    @Test
    fun `complemento com adiantamento em aberto a vencer usa o vencimento dele`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6900, "500", "20261201"), boleto(6901, "500", "20270110")))

        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)

        assertTrue(previa.liberacoesFaltantes.isEmpty(), previa.liberacoesFaltantes.toString())
        assertEquals("2027-01-10", previa.boletosEmitir.single().vencimento)
        assertNull(previa.boletosEmitir.single().vencimentoOriginal)
        verify(adiantamentos, never()).vencimentosPelaCondicao(any(), any(), any())
    }

    @Test
    fun `complemento com o ultimo adiantamento em aberto vencendo hoje vence em 5 dias`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6901, "500", "20261216")))
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)
        assertEquals("2026-12-21", previa.boletosEmitir.single().vencimento)
        verify(adiantamentos).adiantamentosVendaFuturaWithoutSave(any(), org.mockito.kotlin.argThat { dueDate == LocalDate.of(2026, 12, 21) }, anyOrNull())
        verify(adiantamentos, never()).vencimentosPelaCondicao(any(), any(), any())
    }

    @Test
    fun `complemento pela condicao a vista tambem tem pelo menos 5 dias, e a parcela longa fica como esta`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(
            AdiantamentoContrato(6808, 6808, "20260610", BigDecimal("23082.24"), "N", "C", BigDecimal("23082.24"), BigDecimal.ZERO, 0)))
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any())).thenAnswer {
            val metade = it.getArgument<BigDecimal>(1).divide(BigDecimal(2), 2, java.math.RoundingMode.DOWN)
            listOf(br.andrew.sap.model.payment.PaymentDueDates(metade, LocalDate.of(2026, 12, 17)),
                br.andrew.sap.model.payment.PaymentDueDates(it.getArgument<BigDecimal>(1) - metade, LocalDate.of(2027, 1, 16)))
        }
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)
        assertEquals(listOf("2026-12-21", "2027-01-16"), previa.boletosEmitir.map { it.vencimento })
        verify(adiantamentos).adiantamentosVendaFuturaWithoutSave(any(), org.mockito.kotlin.argThat { dueDate == LocalDate.of(2026, 12, 21) }, anyOrNull())
        verify(adiantamentos).adiantamentosVendaFuturaWithoutSave(any(), org.mockito.kotlin.argThat { dueDate == LocalDate.of(2027, 1, 16) }, anyOrNull())
    }

    @Test
    fun `contrato antigo sem condicao usa a do pedido na previa, sem gravar, e grava no PUT da troca`() {
        carrega(contrato().also { it.U_condicaoPagamento = null })
        whenever(condicao.condicaoDoPedido(any())).doReturn(15)
        whenever(batch.run(any<BatchList>())).doReturn(listOf<br.andrew.sap.services.batch.BatchResponse>())
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91)), listOf(produto(1.0)))

        val previa = service.previa(pedido, vendedor)

        assertEquals(15, previa.condicaoPagamento)
        assertTrue(previa.podeConfirmar, previa.erros.toString())
        verify(contratoService, never()).update(any(), any())
        verify(batch, never()).run(any<BatchList>())
        verify(condicao).validaPrecosDaTroca(org.mockito.kotlin.argThat { U_condicaoPagamento == 15 }, any())

        service.executar(confirmado(pedido), vendedor)

        val put = gravado().first()
        assertEquals(BatchMethod.PUT, put.method)
        assertTrue(OData().mapper.writeValueAsString(put.payload).contains("\"U_condicaoPagamento\":15"))
        verify(contratoService, never()).update(any(), any())
    }

    @Test
    fun `sem condicao no pedido original so a troca com produto novo e recusada`() {
        carrega(contrato().also { it.U_condicaoPagamento = null })
        whenever(condicao.condicaoDoPedido(any())).thenThrow(RuntimeException("pedido sem condicao"))

        val comEntrada = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91)), listOf(produto(1.0))), vendedor)
        assertTrue(comEntrada.erros.contains("pedido sem condicao"), comEntrada.erros.toString())
        verify(condicao, never()).validaPrecosDaTroca(any(), any())

        val soSaida = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91))), vendedor)
        assertTrue(soSaida.podeConfirmar, soSaida.erros.toString())
        assertNull(soSaida.condicaoPagamento)
    }

    @Test
    fun `localidade gravada no contrato e usada sem consultar o pedido`() {
        assertEquals(36, service.garanteLocalidade(contrato()))
        verify(orderService, never()).getById(any<Int>())
    }

    @Test
    fun `contrato sem localidade resolve pelo endereco do pedido de origem e guarda a regiao vigente`() {
        val c = contrato().also { it.U_Localidade = null }
        whenever(orderService.getById(79769)).doReturn(OData(linkedMapOf("value" to
            """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"ShipToCode":"FAZENDA"}""")))
        whenever(freteService.localidadeDoEndereco("C0001", "FAZENDA", br.andrew.sap.model.sap.partner.AddresType.bo_ShipTo)).doReturn(40)
        whenever(freteService.regiaoVigente(2)).doReturn(br.andrew.sap.model.sap.cadastro.Regiao().also { it.Code = "R-NORTE" })

        assertEquals(40, service.garanteLocalidade(c))
        assertEquals(40, c.U_Localidade)
        assertEquals("R-NORTE", c.U_RegiaoCode)
    }

    @Test
    fun `contrato sem localidade e sem como resolver mostra a causa real`() {
        val c = contrato().also { it.U_Localidade = null }
        whenever(orderService.getById(79769)).doReturn(OData(linkedMapOf("value" to
            """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"ShipToCode":"FAZENDA"}""")))
        whenever(freteService.localidadeDoEndereco(any(), anyOrNull(), any()))
            .thenThrow(RuntimeException("O endereco de entrega 'FAZENDA' do cliente C0001 nao possui localidade cadastrada"))

        val erro = assertThrows<Exception> { service.garanteLocalidade(c) }
        assertTrue(erro.message!!.contains("não possui localidade de entrega"), erro.message)
        assertTrue(erro.message!!.contains("'FAZENDA'"), erro.message)
        assertNull(c.U_Localidade)
    }

    @Test
    fun `troca so de entrada e permitida`() {
        carrega(contrato())
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)
        assertTrue(previa.erros.isEmpty(), previa.erros.toString())
        assertEquals(0, BigDecimal("10").compareTo(previa.quantidadeAdicionada))
    }

    @Test
    fun `PIX valido no adiantamento que a troca devolve so avisa na previa`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "300", "20270105"), boleto(3, "400", "20270101")))
        documentos(2, 3)
        whenever(classificacao.avisosDoPix(658, listOf(2, 3))).doReturn(listOf("PIX válido até"))
        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)
        assertTrue(previa.erros.isEmpty() && "PIX válido até" in previa.avisos, previa.toString())
        assertEquals(listOf(2, 3), previa.boletosCancelar.map { it.docEntry })
        assertTrue(previa.podeConfirmar)
    }

    @Test
    fun `remocao abate pelo residual e devolve so boleto em aberto sem pagamento`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(
            boleto(1, "500", "20270110", pago = "100"),
            boleto(2, "300", "20270105"),
            boleto(3, "400", "20270101")))
        documentos(1, 2, 3)

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)

        assertTrue(previa.erros.isEmpty(), previa.erros.toString())
        assertEquals(BigDecimal("120.00"), previa.freteNovo)
        // abatimento 529,10 + 60 = 589,10: devolve o 2 (300) e o 3 (400), nunca o 1 (parcialmente pago)
        assertEquals(listOf(2, 3), previa.boletosCancelar.map { it.docEntry })
        val residual = previa.boletosEmitir.single()
        assertEquals(BigDecimal("110.90"), residual.valor)
        assertEquals("2027-01-01", residual.vencimento, "menor vencimento entre os devolvidos, sem renovar")
    }

    @Test
    fun `nao remove quantidade ja entregue`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        entregue("A", 25.0, 150.0)

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)

        assertTrue(previa.erros.any { it.contains("já foram entregues 25") }, previa.erros.toString())
        assertFalse(previa.podeConfirmar)
    }

    /** Como o contrato 159: 622 em notas, 622 em devolucoes, mas so 311 voltaram. Notas menos devolucoes dava zero entregue. */
    @Test
    fun `devolucao lancada em dobro nao libera a remocao do que ja foi entregue`() {
        carrega(contrato(qtd = 311.0, frete = 0.0, tipo = "RETIRADA"))
        fun documentos(tipo: DocumentTypes) = List(2) { Document("C0001", null, listOf(Product("A", "311", "1", 0)), "2").also {
            it.docObjectCode = tipo; it.U_entrega_vf = 1 } }
        whenever(invoiceService.getAll(any<Class<Document>>(), any())).doReturn(documentos(DocumentTypes.oInvoices))
        whenever(creditNotesService.getAll(any<Class<Document>>(), any())).doReturn(documentos(DocumentTypes.oCreditNotes))
        entregueNoSaldo["A"] = "311"
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf(produto(10.0)))

        val previa = service.previa(pedido, vendedor)
        assertTrue(previa.erros.any { "já foram entregues 311 de 311 contratados (saldo 0)" in it }, previa.erros.toString())
        assertThrows<IllegalStateException> { service.executar(pedido, vendedor) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `sem conseguir ler o saldo a remocao falha, e a troca so com entrada nao depende dele`() {
        carrega(contrato(frete = 0.0, tipo = "RETIRADA"))
        val remocao = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf(produto(10.0)))
        whenever(saldoContrato.itens(658)).thenReturn(listOf())
        assertTrue("conferir o saldo de A" in assertThrows<IllegalStateException> { service.previa(remocao, vendedor) }.message!!)
        org.mockito.kotlin.doThrow(IllegalStateException("odbc fora")).whenever(saldoContrato).itens(658)
        assertEquals("odbc fora", assertThrows<IllegalStateException> { service.previa(remocao, vendedor) }.message)
        assertTrue(service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor).erros.isEmpty())
    }

    @Test
    fun `contrato inadimplente exige liberacao e nao grava sem ela`() {
        carrega(contrato())
        whenever(contratoService.temTituloVencidoNoContrato("C0001", 658)).doReturn(true)

        val pedido = PedidoTroca("658", listOf(), listOf(produto(10.0)))
        val previa = service.previa(pedido, vendedor)
        assertEquals(listOf("INADIMPLENCIA_CONTRATO"), previa.liberacoesFaltantes)
        assertFalse(previa.podeConfirmar)

        assertThrows<LiberacaoNecessariaException> { service.executar(pedido, vendedor) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `boleto substituido ja vencido nunca vira hoje + 5 - usa o vencimento da liberacao e guarda o original`() {
        liberacao.clock = service.clock
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(5336, "2385", "20261206")))
        val slDoc = Document("C0001", "2026-12-06", listOf(), "2").also { it.docEntry = 5336; it.DocTotal = "2385" }
        whenever(adiantamentos.getByContratoVendaFutura(any(), any())).doReturn(listOf(slDoc))
        whenever(originais.consultar(any())).thenReturn(mapOf(5336 to VencimentosOriginaisService.DocumentoHana(
            5336, "C0001", BigDecimal("2385"), LocalDate.of(2026, 12, 6), 2, null)))
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())

        val semLiberacao = service.previa(pedido, vendedor)
        assertEquals(listOf("INADIMPLENCIA_CONTRATO"), semLiberacao.liberacoesFaltantes)
        assertNull(semLiberacao.boletosEmitir.single().vencimento)

        val n = nonce(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, LocalDate.of(2026, 12, 30))
        val comLiberacao = service.previa(PedidoTroca("658", pedido.itemSaida, listOf(), liberacoes = listOf(n)), vendedor)
        assertTrue(comLiberacao.podeConfirmar, comLiberacao.toString())
        assertEquals("2026-12-30", comLiberacao.boletosEmitir.single().vencimento)
        assertEquals("2026-12-06", comLiberacao.boletosEmitir.single().vencimentoOriginal)
    }

    @Test
    fun `frete digitado exige a liberacao, que e consumida so depois da gravacao`() {
        carrega(contrato())
        val sem = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0)), freteManualPorUnidade = 1.0), vendedor)
        assertEquals(listOf("FRETE_TROCA"), sem.liberacoesFaltantes)
        verify(freteService, never()).freteUnitario(any(), any(), any())

        val n = nonce(RegraLiberacaoContrato.FRETE_TROCA)
        val pedido = confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n), freteManualPorUnidade = 1.0))
        service.executar(pedido, vendedor)

        val enviado = argumentCaptor<BatchList>()
        verify(batch).run(enviado.capture())
        assertTrue(store.nonces.isEmpty(), "uso unico")
        assertThrows<LiberacaoNecessariaException> { service.executar(pedido, vendedor) }
    }

    @Test
    fun `frete digitado diferente do aprovado no codigo e recusado`() {
        carrega(contrato())
        val n = nonce(RegraLiberacaoContrato.FRETE_TROCA, frete = "30.00")

        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n), freteManualPorUnidade = 0.01), vendedor)
        assertFalse(previa.podeConfirmar)
        assertTrue(previa.erros.any { it.contains("difere do aprovado") && it.contains("R$ 30,00/un") }, previa.erros.toString())

        val pedido = PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n), freteManualPorUnidade = 0.01)
        assertThrows<Exception> { service.executar(pedido, vendedor) }
        verify(batch, never()).run(any<BatchList>())

        val certo = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n), freteManualPorUnidade = 30.0), vendedor)
        assertTrue(certo.erros.isEmpty(), certo.erros.toString())
    }

    @Test
    fun `falha no SAP nao consome a liberacao`() {
        carrega(contrato())
        whenever(batch.run(any<BatchList>())).thenThrow(RuntimeException("SAP recusou"))
        val n = nonce(RegraLiberacaoContrato.FRETE_TROCA)
        val pedido = confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n), freteManualPorUnidade = 1.0))

        assertThrows<RuntimeException> { service.executar(pedido, vendedor) }
        verify(batch).run(any<BatchList>())
        assertEquals(1, store.nonces.size)
    }

    @Test
    fun `desconto acima do limite da comissao exige liberacao de desconto`() {
        carrega(contrato())
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0, desconto = 17.0))), vendedor)
        assertEquals(listOf("DESCONTO_CONTRATO"), previa.liberacoesFaltantes)
        assertTrue(previa.avisos.any { it.contains("17.00%") && it.contains("12.00%") }, previa.avisos.toString())
    }

    @Test
    fun `troca liberada por desconto grava o registro de auditoria no mesmo batch`() {
        carrega(contrato())
        val registro = br.andrew.sap.model.sistema.LiberacaoDesconto("c1", "n", "DESCONTO_CONTRATO", "CONTRATO_VF", 658,
            "C0001", "2", "Liberador", "L", "Vendedor", "V1", "2026-12-16", "11:00:00", "CONSUMIDA", "B")
        whenever(registroDesconto.montar(any(), any(), anyOrNull(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), anyOrNull(), any()))
            .doReturn(registro)
        val n = nonce(RegraLiberacaoContrato.DESCONTO_CONTRATO)
        val pedido = confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0, desconto = 17.0)), liberacoes = listOf(n)))
        clearInvocations(registroDesconto)
        service.executar(pedido, vendedor)

        val enviado = argumentCaptor<BatchList>()
        verify(batch).run(enviado.capture())
        verify(registroDesconto).montar(org.mockito.kotlin.eq("DESCONTO_CONTRATO"), org.mockito.kotlin.eq("CONTRATO_VF"),
            org.mockito.kotlin.eq(658), org.mockito.kotlin.eq("C0001"), anyOrNull(),
            org.mockito.kotlin.eq(br.andrew.sap.services.pricing.LiberacaoDescontoService.Pessoa("L", "Liberador")),
            org.mockito.kotlin.eq(br.andrew.sap.services.pricing.LiberacaoDescontoService.Pessoa("V1", "Vendedor")),
            any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `previa nao pega a trava do contrato e a troca grava dentro dela, verificando antes do SAP`() {
        val ordem = mutableListOf<String>()
        val comTrava = servicoComOrdem(ordem, liberacao)
        val pedido = PedidoTroca("658", listOf(), listOf(produto(10.0)))

        val confirmado = confirmado(pedido, comTrava)
        assertFalse("trava" in ordem)

        ordem.clear()
        comTrava.executar(confirmado, vendedor)
        // the contract is re-read (and the plan redone) inside the lock, before verificar and SAP
        assertEquals("trava", ordem.first())
        assertTrue("ler" in ordem.subList(1, ordem.size), ordem.toString())
        assertEquals(listOf("verificar", "sap"), ordem.filter { it != "ler" && it != "trava" })
        assertTrue(ordem.lastIndexOf("ler") < ordem.indexOf("verificar"), ordem.toString())
    }

    @Test
    fun `troca com FRETE_TROCA reserva o nonce antes do SAP e consome so depois`() {
        val ordem = mutableListOf<String>()
        val gravando = object : br.andrew.sap.services.security.liberacao.LiberacaoStore by store {
            override fun reservar(hashes: List<String>, token: String, ttl: java.time.Duration) =
                store.reservar(hashes, token, ttl).also { ordem += "reservar" }
            override fun consumir(hash: String, liberacao: br.andrew.sap.services.security.liberacao.Liberacao, token: String) {
                ordem += "consumir"
                store.consumir(hash, liberacao, token)
            }
        }
        val liberacaoComOrdem = LiberacaoContratoService(gravando, otp, mock<TelegramRequestService>(), 30, 5, 5, 10, 60)
        val comTrava = servicoComOrdem(ordem, liberacaoComOrdem)
        val janela = otp.janelaAtual()
        liberacaoComOrdem.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, janela, Solicitante("L", "Liberador"),
            frete = BigDecimal("1.00"))
        val n = liberacaoComOrdem.trocarCodigo(658, "FRETE_TROCA", otp.gerar("FRETE_TROCA", janela, "658"), vendedor).nonce
        val pedido = confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n), freteManualPorUnidade = 1.0), comTrava)
        ordem.clear()

        comTrava.executar(pedido, vendedor)

        val semLeitura = ordem.filter { it != "ler" }
        assertEquals(listOf("trava", "reservar", "verificar", "sap", "consumir"), semLeitura)
        assertTrue(ordem.lastIndexOf("ler") < ordem.indexOf("reservar"), ordem.toString())
    }

    @Test
    fun `falha apos batch confirmado tem resultado incerto`() {
        val ordem = mutableListOf<String>()
        val servico = servicoComOrdem(ordem, liberacao)
        val historico = mock<br.andrew.sap.services.rastreio.HistoricoContratoService>()
        servico.historico = historico
        org.mockito.kotlin.doThrow(IllegalStateException("audit"))
            .whenever(historico).registrarTroca(any(), any(), any(), any())
        val pedido = confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0))), servico)
        assertThrows<ResultadoTrocaIncertoException> { servico.executar(pedido, vendedor) }
        verify(batch).run(any<BatchList>())
    }

    @Test
    fun `leitura que esgota o tempo antes do envio e nada gravado, nao resultado incerto`() {
        val servico = servicoComOrdem(mutableListOf(), liberacao)
        whenever(contratoService.getById("658")).thenThrow(org.springframework.web.client.ResourceAccessException("I/O error", java.net.SocketTimeoutException("Read timed out")))
        val erro = assertThrows<br.andrew.sap.services.abstracts.SapIndisponivelException> { servico.executar(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor) }
        assertEquals("NADA_GRAVADO", erro.codigo)
        assertTrue(!LiberacaoContratoService.resultadoIncerto(erro))
        verify(batch, org.mockito.kotlin.never()).run(any<BatchList>())
    }

    @Test
    fun `troca que nem saiu nao e incerta e devolve a liberacao`() {
        val ordem = mutableListOf<String>()
        val servico = servicoComOrdem(ordem, liberacao)
        org.mockito.kotlin.doThrow(org.springframework.web.client.ResourceAccessException("I/O error", java.net.ConnectException("Connection refused"))).whenever(batch).run(any<BatchList>())
        val janela = otp.janelaAtual()
        liberacao.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, janela, Solicitante("L", "Liberador"), frete = BigDecimal("1.00"))
        val n = liberacao.trocarCodigo(658, "FRETE_TROCA", otp.gerar("FRETE_TROCA", janela, "658"), vendedor).nonce
        val pedido = confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0)), liberacoes = listOf(n), freteManualPorUnidade = 1.0), servico)
        repeat(2) { assertEquals("NADA_GRAVADO", assertThrows<br.andrew.sap.services.abstracts.SapIndisponivelException> { servico.executar(pedido, vendedor) }.codigo) }
        verify(batch, org.mockito.kotlin.times(2)).run(any<BatchList>())
    }

    private fun servicoComOrdem(ordem: MutableList<String>, liberacaoService: LiberacaoContratoService): TrocaContratoService {
        carrega(contrato())
        val contratoLido = contratoService.getById("658")
        whenever(contratoService.getById("658")).thenAnswer { ordem += "ler"; contratoLido }
        val adiantamentosLidos = classificacao.classificar(658)
        whenever(classificacao.classificar(658)).thenAnswer { ordem += "ler"; adiantamentosLidos }
        val trava = mock<TravaContratoVendaFutura>()
        whenever(trava.executar<List<br.andrew.sap.services.batch.BatchResponse>>(any(), any())).thenAnswer {
            ordem += "trava"
            @Suppress("UNCHECKED_CAST")
            (it.getArgument<Any>(1) as (() -> Unit) -> List<br.andrew.sap.services.batch.BatchResponse>).invoke { ordem += "verificar" }
        }
        whenever(batch.run(any<BatchList>())).thenAnswer { ordem += "sap"; listOf<br.andrew.sap.services.batch.BatchResponse>() }
        return TrocaContratoService(contratoService, orderService, invoiceService, creditNotesService, itemService,
            comissaoService, freteService, condicao, adiantamentos, classificacao, liberacaoService, trava, batch,
            DescontoTrocaService(LimiteDescontoService(comissaoService, prazos)), registroDesconto, originais, reservasRetirada)
            .also { it.saldoContrato = saldoContrato }
    }

    @Test
    fun `retirada nao calcula frete nem consulta regiao`() {
        carrega(contrato(frete = 0.0, tipo = "RETIRADA"))
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)
        assertTrue(previa.erros.isEmpty(), previa.erros.toString())
        assertEquals(BigDecimal("0.00"), previa.freteNovo)
        verify(freteService, never()).freteUnitario(any(), any(), any())
    }

    @Test
    fun `contrato antigo resolve o tipo pelo Incoterms do pedido de origem`() {
        carrega(contrato(tipo = null))
        val pedido = OrderSales("C0001", "2026-10-08", listOf()).also { it.Incoterms = 9 }
        whenever(orderService.getById(79769)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido))))

        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)

        assertEquals("RETIRADA", previa.tipoFrete)
        assertTrue(previa.erros.any { it.contains("retirada com valor de frete") }, previa.erros.toString())
    }

    @Test
    fun `entrega com frete zero e bloqueada`() {
        carrega(contrato(frete = 0.0))
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)
        assertTrue(previa.erros.any { it.contains("Contrato de entrega sem valor de frete") })
        assertThrows<IllegalStateException> { service.executar(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor) }
    }

    @Test
    fun `data das SQLQueries sem separador e aceita`() {
        assertEquals(LocalDate.of(2027, 1, 26), service.data("20270126"))
        assertEquals(LocalDate.of(2027, 1, 26), service.data("2027-01-26T00:00:00Z"))
    }

    private fun pago(docEntry: Int, total: String) =
        AdiantamentoContrato(docEntry, docEntry, "20260610", BigDecimal(total), "N", "C", BigDecimal(total), BigDecimal.ZERO, 0)

    private fun documentos(vararg ids: Int) {
        val docs = ids.map { id ->
            val json = OData().mapper.writeValueAsString(Document("C0001", "2027-01-01", listOf(), "2").also { it.docEntry = id; it.DocTotal = "1767.30" })
            assertFalse(json.contains("U_vencimento_original"), json)
            OData(linkedMapOf("value" to json)).tryGetValue<Document>().also {
                it.DocTotal = "1767.30"
                it.docEntry = id
            }
        }
        whenever(adiantamentos.getByContratoVendaFutura(any(), any())).doReturn(docs)
        whenever(originais.consultar(any())).thenAnswer { call ->
            val byId = docs.associateBy { it.docEntry }
            call.getArgument<List<Int>>(0).associateWith { id ->
                val doc = byId[id] ?: error("missing test ODPI $id")
                VencimentosOriginaisService.DocumentoHana(id, doc.CardCode,
                    BigDecimal(doc.DocTotal!!), LocalDate.parse(doc.DocDueDate!!.take(10)),
                    doc.getBPL_IDAssignedToInvoice().toIntOrNull(), null)
            }
        }
    }

    private fun entregue(item: String, quantidade: Double, frete: Double) {
        entregueNoSaldo[item] = quantidade.toString()
        whenever(invoiceService.getAll(any<Class<Document>>(), any())).doReturn(listOf(
            Document("C0001", null, listOf(Product(item, quantidade.toString(), "1", 0)), "2").also {
                it.docObjectCode = DocumentTypes.oInvoices; it.U_entrega_vf = 1
                it.documentAdditionalExpenses = mutableListOf(AdditionalExpenses.frete(frete))
            }))
    }

    /** O que a troca mandou gravar no SAP, na ordem. */
    private fun gravado(): List<br.andrew.sap.services.batch.BatchItem> {
        val enviado = argumentCaptor<BatchList>()
        verify(batch).run(enviado.capture())
        return enviado.firstValue.toList()
    }

    @Test
    fun `so incluir - grava o contrato maior com o frete da quantidade incluida e o complemento da previa`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6808, "23082.24", "20270126")))
        val pedido = PedidoTroca("658", listOf(), listOf(produto(10.0)))

        val previa = service.previa(pedido, vendedor)
        assertTrue(previa.podeConfirmar, previa.erros.toString())
        // 10 x 53,00 de produto + 10 x 21,447 de frete
        assertEquals(BigDecimal("530.00"), previa.diferencaProdutos)
        assertEquals(BigDecimal("214.47"), previa.diferencaFrete)
        assertEquals(BigDecimal("744.47"), previa.diferencaTotal)

        service.executar(confirmado(pedido), vendedor)

        val itens = gravado()
        assertEquals(listOf(BatchMethod.PUT, BatchMethod.POST), itens.map { it.method })
        val novo = itens[0].payload as Contrato
        assertEquals(listOf("A" to 400.0, "B" to 10.0), novo.itens.map { it.U_itemCode to it.U_quantity })
        assertEquals(previa.freteNovo.toDouble(), novo.U_valorFrete)
        // o mock do adiantamento leva o valor na quantidade da linha
        assertEquals("744.47", (itens[1].payload as Document).DocumentLines.single().Quantity)
        verify(adiantamentos, never()).devolucaoAdiantamentoVendaFutura(any())
    }

    @Test
    fun `so remover com adiantamento em aberto - grava o contrato menor, devolve o adiantamento e emite o residual da previa`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270105")))
        documentos(2)
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())

        val previa = service.previa(pedido, vendedor)
        assertTrue(previa.podeConfirmar, previa.erros.toString())
        assertEquals(BigDecimal("-529.10"), previa.diferencaProdutos)
        assertEquals(BigDecimal("-60.00"), previa.diferencaFrete)
        assertEquals(BigDecimal("-589.10"), previa.diferencaTotal)
        assertEquals(BigDecimal("1178.20"), previa.boletosEmitir.single().valor)

        service.executar(confirmado(pedido), vendedor)

        val itens = gravado()
        assertEquals(listOf(BatchMethod.PUT, BatchMethod.PATCH, BatchMethod.POST, BatchMethod.POST), itens.map { it.method })
        val novo = itens[0].payload as Contrato
        assertEquals(20.0, novo.itens.single().U_quantity)
        assertEquals(120.0, novo.U_valorFrete)
        assertTrue(itens[2].payload is br.andrew.sap.model.sap.documents.CreditNotes)
        assertEquals("1178.20", (itens[3].payload as Document).DocumentLines.single().Quantity)
        // sem produto novo nao ha preco, comissao nem frete de tabela a consultar
        verify(condicao, never()).validaPrecosDaTroca(any(), any())
        verify(freteService, never()).freteUnitario(any(), any(), any())
    }

    @Test
    fun `so remover o valor exato do adiantamento em aberto nao emite residual`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(pago(1, "1178.20"), boleto(2, "589.10", "20270105")))
        documentos(1, 2)

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)

        assertTrue(previa.podeConfirmar, previa.erros.toString())
        assertEquals(listOf(2), previa.boletosCancelar.map { it.docEntry }, "o pago nunca e devolvido")
        assertTrue(previa.boletosEmitir.isEmpty())
    }

    @Test
    fun `complemento de ate dez centavos e absorvido, sem adiantamento`() {
        carrega(contrato(frete = 0.0, tipo = "RETIRADA"))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6808, "21164.00", "20270126")))
        fun previa(qtd: Double) = service.previa(PedidoTroca("658", listOf(ItemTroca("A", qtd, 52.91)), listOf(produto(qtd))), vendedor)

        val absorvida = previa(1.0)
        assertTrue(absorvida.podeConfirmar, absorvida.erros.toString())
        assertEquals(BigDecimal("0.09"), absorvida.diferencaTotal, "a diferenca continua visivel")
        assertTrue(absorvida.boletosEmitir.isEmpty())
        assertTrue(absorvida.avisos.any { "R$ 0,09 é absorvido (até R$ 0,10)" in it }, absorvida.avisos.toString())

        assertEquals(BigDecimal("0.18"), previa(2.0).boletosEmitir.single().valor)
    }

    @Test
    fun `parcelas da condicao de ate dez centavos sao juntadas sem mudar o total`() {
        carrega(contrato(frete = 0.0, tipo = "RETIRADA"))
        whenever(classificacao.classificar(658)).doReturn(listOf(pago(6808, "21164.00")))
        fun emitir(vararg valores: String): List<Pair<String, String?>> {
            org.mockito.kotlin.doReturn(valores.mapIndexed { i, v ->
                br.andrew.sap.model.payment.PaymentDueDates(BigDecimal(v), LocalDate.of(2027, 1 + i, 15)) })
                .whenever(adiantamentos).vencimentosPelaCondicao(any(), any(), any())
            return service.previa(PedidoTroca("658", listOf(ItemTroca("A", 2.0, 52.91)), listOf(produto(2.0))), vendedor)
                .boletosEmitir.map { it.valor.toPlainString() to it.vencimento }
        }

        assertEquals(listOf("0.18" to "2027-02-15"), emitir("0.06", "0.06", "0.06"))
        assertEquals(listOf("0.12" to "2027-01-15", "0.11" to "2027-03-15"), emitir("0.12", "0.05", "0.06"))
        assertEquals(listOf("0.11" to "2027-01-15", "0.12" to "2027-02-15"), emitir("0.11", "0.12"))
    }

    @Test
    fun `contrato ate dez centavos menor - credito fica no adiantamento, pago ou em aberto, sem devolver nem reemitir`() {
        // sai 1 A de 52,91 e entra B a 53,00: 0,997 = 52,84 (0,07 a menos) e 0,996 = 52,79 (0,12 a menos)
        fun pedido(b: Double) = PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91)), listOf(produto(b)))
        listOf(pago(1, "21164.00") to "crédito do cliente", boleto(1, "21164.00", "20270126") to "ainda está sendo cobrado").forEach { (adiantamento, destino) ->
            carrega(contrato(frete = 0.0, tipo = "RETIRADA"))
            whenever(classificacao.classificar(658)).doReturn(listOf(adiantamento))
            documentos(1)
            val previa = service.previa(pedido(0.997), vendedor)
            assertTrue(previa.podeConfirmar, previa.erros.toString())
            assertEquals(BigDecimal("-0.07"), previa.diferencaTotal)
            assertTrue(previa.boletosCancelar.isEmpty() && previa.boletosEmitir.isEmpty())
            assertTrue(previa.avisos.any { "R$ 0,07 menor" in it && destino in it }, previa.avisos.toString())
        }
        assertEquals(listOf(1), service.previa(pedido(0.996), vendedor).boletosCancelar.map { it.docEntry }, "acima do limite segue a regra normal")

        service.executar(confirmado(pedido(0.997)), vendedor)
        assertEquals(listOf(BatchMethod.PUT), gravado().map { it.method }, "so o contrato")
    }

    @Test
    fun `centavos acumulados de varias trocas aparecem na previa quando passam de dez, sem devolver nem recusar`() {
        // contrato de 21.164,00; a troca muda -0,07 (B 0,997) ou +0,09 (B 1,0)
        fun previa(adiantado: String, b: Double, vararg outros: AdiantamentoContrato): PreviaTroca {
            carrega(contrato(frete = 0.0, tipo = "RETIRADA"))
            whenever(classificacao.classificar(658)).doReturn(listOf(pago(1, adiantado)) + outros)
            return service.previa(PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91)), listOf(produto(b))), vendedor).also {
                assertTrue(it.podeConfirmar, it.erros.toString())
                assertTrue(it.boletosCancelar.isEmpty() && it.boletosEmitir.isEmpty())
            }
        }
        fun acumulado(p: PreviaTroca) = p.avisos.filter { "Depois da troca" in it }

        assertTrue(acumulado(previa("21164.03", 0.997)).isEmpty(), "0,10 no total ainda nao passa")
        acumulado(previa("21164.04", 0.997)).single().let { assertTrue("R$ 0,11 a mais" in it && "crédito do cliente" in it && "cobrado" !in it, it) }
        // em aberto o cliente ainda nao pagou a sobra: nao e credito
        acumulado(previa("21064.04", 0.997, boleto(2, "100.00", "20270126"))).single()
            .let { assertTrue("R$ 0,11 a mais" in it && "ainda está sendo cobrado" in it && "crédito" !in it, it) }
        acumulado(previa("21163.99", 0.997, boleto(2, "100.05", "20270126", pago = "100.00"))).single()
            .let { assertTrue("R$ 100,11 a mais" in it && "R$ 0,05 ainda estão sendo cobrados" in it && "restante é crédito" in it, it) }
        assertTrue(acumulado(previa("21163.99", 1.0)).isEmpty(), "0,10 no total ainda nao passa")
        acumulado(previa("21163.98", 1.0)).single().let { assertTrue("R$ 0,11 a menos" in it && "Gerar adiantamentos" in it, it) }
        assertTrue(acumulado(previa("21164.50", 1.0)).single().contains("R$ 0,41 a mais"), "sentidos opostos se compensam")
    }

    @Test
    fun `acumulado conta o que a propria troca devolve e emite`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        documentos(1, 2)
        // reduz 10 A: devolve o 2 e reemite o residual; o que sobra e so a diferenca que ja existia (0,30)
        fun avisos(pagoAntes: String): List<String> {
            whenever(classificacao.classificar(658)).doReturn(listOf(pago(1, pagoAntes), boleto(2, "689.10", "20270105")))
            val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)
            assertEquals(listOf(2), previa.boletosCancelar.map { it.docEntry }); assertEquals(1, previa.boletosEmitir.size)
            return previa.avisos.filter { "Depois da troca" in it }
        }
        val total = contrato(qtd = 30.0, frete = 180.0).total().setScale(2, java.math.RoundingMode.HALF_UP)
        val exato = total - BigDecimal("689.10")
        assertTrue(avisos(exato.toPlainString()).isEmpty())
        // o residual reemitido esta em aberto
        avisos((exato + BigDecimal("0.30")).toPlainString()).single().let { assertTrue("R$ 0,30 a mais" in it && "ainda está sendo cobrado" in it, it) }
    }

    @Test
    fun `residual de ate dez centavos e absorvido - devolve o adiantamento e nao emite outro`() {
        fun pedido() = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())
        fun prepara(total: String) {
            carrega(contrato(qtd = 30.0, frete = 180.0))
            whenever(classificacao.classificar(658)).doReturn(listOf(pago(1, "1178.10"), boleto(2, total, "20270105")))
            documentos(1, 2)
        }

        prepara("589.21")
        assertEquals(BigDecimal("0.11"), service.previa(pedido(), vendedor).boletosEmitir.single().valor)

        prepara("589.20")
        org.mockito.kotlin.clearInvocations(originais)
        val previa = service.previa(pedido(), vendedor)
        assertTrue(previa.podeConfirmar, previa.erros.toString())
        assertEquals(listOf(2), previa.boletosCancelar.map { it.docEntry })
        assertTrue(previa.boletosEmitir.isEmpty())
        assertTrue(previa.avisos.any { "R$ 0,10 é absorvido" in it }, previa.avisos.toString())
        verify(originais, never()).consultar(any())

        service.executar(confirmado(pedido()), vendedor)
        assertEquals(listOf(BatchMethod.PUT, BatchMethod.PATCH, BatchMethod.POST), gravado().map { it.method }, "contrato e devolucao, sem adiantamento novo")
    }

    @Test
    fun `so remover com o contrato todo pago e recusado - a troca nunca devolve adiantamento pago`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(pago(1, "1767.30")))
        documentos(1)
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())

        val previa = service.previa(pedido, vendedor)

        assertFalse(previa.podeConfirmar)
        assertTrue(previa.erros.any { it.contains("R$ 589,10") && it.contains("trate o crédito com o financeiro") }, previa.erros.toString())
        assertEquals(BigDecimal("-589.10"), previa.diferencaTotal, "a tela mostra o credito mesmo bloqueado")
        assertTrue(previa.boletosCancelar.isEmpty())
        assertThrows<IllegalStateException> { service.executar(pedido, vendedor) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `so remover antes de gerar os adiantamentos grava so o contrato`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())

        assertTrue(service.previa(pedido, vendedor).avisos.any { it.contains("nada a devolver") })
        service.executar(confirmado(pedido), vendedor)

        assertEquals(listOf(BatchMethod.PUT), gravado().map { it.method })
    }

    @Test
    fun `os dois lados com saldo negativo abate pela quantidade liquida e devolve adiantamento`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270105")))
        documentos(2)
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf(produto(4.0)))

        val previa = service.previa(pedido, vendedor)

        assertTrue(previa.podeConfirmar, previa.erros.toString())
        // produtos -529,10 + 212,00; frete so das 6 liquidas x 6,00
        assertEquals(BigDecimal("-317.10"), previa.diferencaProdutos)
        assertEquals(BigDecimal("-36.00"), previa.diferencaFrete)
        service.executar(confirmado(pedido), vendedor)
        assertEquals(listOf(BatchMethod.PUT, BatchMethod.PATCH, BatchMethod.POST, BatchMethod.POST), gravado().map { it.method })
    }

    @Test
    fun `sem itens dos dois lados e erro na previa e na gravacao`() {
        carrega(contrato())
        val pedido = PedidoTroca("658", listOf(), listOf())

        val previa = service.previa(pedido, vendedor)

        assertFalse(previa.podeConfirmar)
        assertTrue(previa.erros.any { it.contains("Informe os itens") }, previa.erros.toString())
        assertThrows<IllegalStateException> { service.executar(pedido, vendedor) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `remover o contrato inteiro aponta para o cancelamento`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270105")))
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 30.0, 52.91)), listOf())

        val previa = service.previa(pedido, vendedor)

        assertFalse(previa.podeConfirmar)
        assertTrue("Não é possível remover todos os produtos do contrato pela troca. Para desistir do contrato inteiro, " +
            "use \"Cancelar Contrato\"." in previa.erros, previa.erros.toString())
        assertThrows<IllegalStateException> { service.executar(pedido, vendedor) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `contrato ja parcialmente entregue pode remover todo o saldo, e o frete fica igual ao faturado`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        entregue("A", 20.0, 120.0)
        whenever(classificacao.classificar(658)).doReturn(listOf(pago(1, "1178.20"), boleto(2, "589.10", "20270105")))
        documentos(1, 2)

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)

        assertTrue(previa.podeConfirmar, previa.erros.toString())
        assertEquals(0, BigDecimal("20").compareTo(previa.quantidadeNova))
        assertEquals(BigDecimal("120.00"), previa.freteNovo)
    }

    @Test
    fun `quantidade zero ou negativa e recusada dos dois lados`() {
        carrega(contrato())
        listOf(
            PedidoTroca("658", listOf(ItemTroca("A", 0.0, 52.91)), listOf()),
            PedidoTroca("658", listOf(ItemTroca("A", -5.0, 52.91)), listOf()),
            PedidoTroca("658", listOf(), listOf(produto(0.0))),
            PedidoTroca("658", listOf(), listOf(produto(-5.0))),
        ).forEach { pedido ->
            val previa = service.previa(pedido, vendedor)
            assertFalse(previa.podeConfirmar)
            assertTrue(previa.erros.any { it.contains("maior que zero") }, previa.erros.toString())
        }
    }

    @Test
    fun `JSON sem um dos lados vale como lista vazia`() {
        val mapper = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()
        val soRemove = mapper.readValue("""{"docEntry":"658","itemSaida":[{"itemCode":"A","quantidade":1,"precoNegociado":5}]}""", PedidoTroca::class.java)
        assertEquals(1, soRemove.itemSaida.size)
        assertTrue(soRemove.itemRecebido.isEmpty())
        assertTrue(mapper.readValue("""{"docEntry":"658","itemRecebido":[]}""", PedidoTroca::class.java).itemSaida.isEmpty())
    }

    @Test
    fun `previa mostra a regiao e a localidade da tabela quando a quantidade adicionada consulta o frete`() {
        carrega(contrato())
        whenever(freteService.nomeLocalidade(36)).doReturn("Porto Velho")

        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)

        assertEquals(LocalFrete("FABRICA", null, 36, "Porto Velho", usadoNaTabela = true), previa.localFrete)
        verify(freteService, never()).localParaExibicao(anyOrNull(), anyOrNull())
    }

    @Test
    fun `so remover mostra a regiao vigente e a localidade do contrato sem consultar a tabela`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(freteService.localParaExibicao(2, 36)).doReturn(LocalFrete("R1", "Regiao Norte", 36, "Porto Velho"))

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)

        assertEquals(LocalFrete("R1", "Regiao Norte", 36, "Porto Velho"), previa.localFrete)
        verify(freteService, never()).freteUnitario(any(), any(), any())
    }

    @Test
    fun `falha ao descrever o local do frete nao derruba a previa`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(freteService.localParaExibicao(anyOrNull(), anyOrNull())).thenThrow(RuntimeException("SL fora"))

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)

        assertNull(previa.localFrete)
        assertTrue(previa.erros.isEmpty(), previa.erros.toString())
    }

    @Test
    fun `retirada nao mostra local de frete`() {
        carrega(contrato(frete = 0.0, tipo = "RETIRADA"))
        assertNull(service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor).localFrete)
    }

    @Test
    fun `confirmacao igual a previa grava`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(6808, "23082.24", "20270126")))

        service.executar(confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0)))), vendedor)

        verify(batch).run(any<BatchList>())
    }

    @Test
    fun `troca confirmada vai para o historico com o frete, o adiantamento devolvido e o emitido`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270105")))
        documentos(2)
        whenever(batch.run(any<BatchList>())).doReturn(respostaMultipartSap(
            204 to null,
            204 to null,
            201 to """{"DocObjectCode":"oCreditNotes","DocEntry":40,"DocNum":4}""",
            201 to """{"DocObjectCode":"oDownPayments","DocEntry":900,"DocNum":77,"DocTotal":1178.20}"""))

        service.executar(confirmado(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())), vendedor)

        val linhas = historico.linhas()
        assertEquals(listOf("TROCA", "ADIANTAMENTO_DEVOLVIDO", "SALDO_EMITIDO"), linhas.map { it.U_Tipo })
        val troca = linhas[0]
        assertEquals(658, troca.U_Contrato)
        assertEquals(-589.10, troca.U_Valor)
        assertEquals(180.0, troca.U_FreteAntes)
        assertEquals(120.0, troca.U_FreteDepois)
        assertTrue(troca.U_Detalhe!!.contains("Sai: A 10"), troca.U_Detalhe)
        assertEquals("ADIANTAMENTO_DEVOLVIDO-ODPI-2-C658", linhas[1].Code)
        assertEquals(1767.30, linhas[1].U_Valor)
        assertEquals("SALDO_EMITIDO-ODPI-900-C658", linhas[2].Code)
        assertEquals(77, linhas[2].U_DocNum)
        assertTrue(troca.Code.matches(Regex("TROCA-[0-9a-f]{32}-C658")), troca.Code)

        // a mesma troca de novo (nova tentativa) repete o Code; o SAP recusa a repetida e nada duplica
        service.executar(confirmado(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())), vendedor)
        assertEquals(troca.Code, historico.linhas().filter { it.U_Tipo == "TROCA" }.map { it.Code }.distinct().single())
        // outra troca, com outro adiantamento criado pelo SAP, e outra linha
        whenever(batch.run(any<BatchList>())).doReturn(respostaMultipartSap(
            201 to """{"DocObjectCode":"oDownPayments","DocEntry":901,"DocNum":78,"DocTotal":1178.20}"""))
        service.executar(confirmado(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())), vendedor)
        assertEquals(2, historico.linhas().filter { it.U_Tipo == "TROCA" }.map { it.Code }.distinct().size)
    }

    /** O mesmo item em duas linhas: a posicao e a do LineId, nao a da lista, e a linha removida inteira tambem tem a dela. */
    @Test
    fun `historico da troca diz de qual linha saiu o item repetido`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        val c = contrato(qtd = 5.0, frete = 0.0, tipo = "RETIRADA")
        c.itens.add(0, Item("A", "Racao", 80.0, 10.0, 80.0, 0.0, 1.0, "SC").also { it.LineId = 3 })
        c.itens.add(Item("C", "Milho", 10.0, 10.0, 10.0, 0.0, 1.0, "SC").also { it.LineId = 1 })
        carrega(c)
        whenever(batch.run(any<BatchList>())).thenReturn(listOf())
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any())).thenAnswer {
            listOf(br.andrew.sap.model.payment.PaymentDueDates(it.getArgument<BigDecimal>(1), LocalDate.of(2027, 1, 15)))
        }
        service.executar(confirmado(PedidoTroca("658", listOf(ItemTroca("A", 2.0, 80.0, 3), ItemTroca("A", 5.0, 52.91, 0),
            ItemTroca("C", 1.0, 10.0, 1)), listOf(produto(20.0)))), vendedor)
        assertEquals("Sai: A 2 (linha 2), A 5 (linha 1), C 1; entra: B 20", historico.linhas().single { it.U_Tipo == "TROCA" }.U_Detalhe)
    }

    @Test
    fun `troca recusada pela previa divergente ou pelo SAP nao vai para o historico`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        carrega(contrato())
        assertThrows<PreviaDivergenteException> { service.executar(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor) }
        whenever(batch.run(any<BatchList>())).thenThrow(RuntimeException("SAP recusou"))
        assertThrows<RuntimeException> { service.executar(confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0)))), vendedor) }
        assertTrue(historico.linhas().isEmpty())
    }

    @Test
    fun `frete da tabela mudou entre a previa e a confirmacao - 409 com a previa nova, nada gravado nem reservado`() {
        carrega(contrato())
        val n = nonce(RegraLiberacaoContrato.DESCONTO_CONTRATO)
        val pedido = confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0, desconto = 17.0)), liberacoes = listOf(n)))
        assertEquals(BigDecimal("3094.47"), pedido.previaEsperada!!.freteNovo)
        whenever(freteService.freteUnitario(any(), any(), any())).thenAnswer {
            FreteTabela("FABRICA", 36, 322.0, 200, 6.35, 1.0, it.getArgument(2), 50, BigDecimal("25.0000"))
        }

        val erro = assertThrows<PreviaDivergenteException> { service.executar(pedido, vendedor) }

        assertTrue(erro.message!!.contains("Revise a prévia"), erro.message)
        assertTrue(erro.motivo.startsWith("antes R$ "), erro.motivo)
        assertEquals(BigDecimal("3130.00"), erro.previa.freteNovo, "a resposta leva a previa recalculada")
        verify(batch, never()).run(any<BatchList>())
        assertEquals(1, store.nonces.size, "liberacao nao reservada nem consumida")
        // a mesma liberacao confirma a previa nova
        service.executar(confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0, desconto = 17.0)), liberacoes = listOf(n))), vendedor)
        verify(batch).run(any<BatchList>())
    }

    @Test
    fun `adiantamento pago entre a previa e a confirmacao muda o plano e e recusado`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(1, "1178.20", "20270105"), boleto(2, "589.10", "20270110")))
        documentos(1, 2)
        val pedido = confirmado(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()))
        // o boleto 2 (o que a previa devolvia) foi pago: agora a troca devolveria o 1 e emitiria residual
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(1, "1178.20", "20270105"), pago(2, "589.10")))

        val erro = assertThrows<PreviaDivergenteException> { service.executar(pedido, vendedor) }

        assertEquals("itens, adiantamentos, vencimentos ou liberações da troca", erro.motivo)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `confirmacao sem previa e recusada`() {
        carrega(contrato())
        val erro = assertThrows<PreviaDivergenteException> { service.executar(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor) }
        assertEquals("a confirmação veio sem a prévia", erro.motivo)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `tolerancia de um centavo nos valores, assinatura exata`() {
        carrega(contrato())
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor)
        val um = BigDecimal("0.01")
        assertNull(service.divergencia(previa, PreviaEsperada(previa.diferencaTotal.add(um), previa.freteNovo.subtract(um), previa.assinatura)))
        assertTrue(service.divergencia(previa, PreviaEsperada(previa.diferencaTotal.add(BigDecimal("0.02")), previa.freteNovo, previa.assinatura))!!.startsWith("antes "))
        assertTrue(service.divergencia(previa, PreviaEsperada(previa.diferencaTotal, previa.freteNovo.add(BigDecimal("0.02")), previa.assinatura))!!.startsWith("frete"))
        assertTrue(service.divergencia(previa, PreviaEsperada(previa.diferencaTotal, previa.freteNovo, "outra")) != null)
    }

    @Test
    fun `assinatura e estavel entre previas iguais e muda com a quantidade`() {
        carrega(contrato())
        val a = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor).assinatura
        carrega(contrato())
        val b = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0))), vendedor).assinatura
        carrega(contrato())
        val c = service.previa(PedidoTroca("658", listOf(), listOf(produto(11.0))), vendedor).assinatura
        assertEquals(32, a.length)
        assertEquals(a, b)
        assertTrue(a != c)
    }

    @Test
    fun `mesmo adiantamento devolvido com outro valor muda o residual e diverge, com o total igual`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "100.00", "20270105")))
        documentos(2)
        val pedido = confirmado(PedidoTroca("658", listOf(ItemTroca("A", 1.0, 52.91)), listOf()))
        assertEquals(BigDecimal("41.09"), service.previa(pedido, vendedor).boletosEmitir.single().valor)
        // o mesmo adiantamento passou a valer R$ 150: devolve o mesmo DocEntry, mas o residual vira R$ 91,09
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "150.00", "20270105")))

        val erro = assertThrows<PreviaDivergenteException> { service.executar(pedido, vendedor) }

        assertEquals(pedido.previaEsperada!!.diferencaTotal, erro.previa.diferencaTotal, "o total nao mudou")
        assertEquals(pedido.previaEsperada!!.freteNovo, erro.previa.freteNovo)
        assertEquals(BigDecimal("91.09"), erro.previa.boletosEmitir.single().valor)
        assertEquals("itens, adiantamentos, vencimentos ou liberações da troca", erro.motivo)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `parcelas da condicao com outro rateio nas mesmas datas divergem`() {
        carrega(contrato())
        whenever(classificacao.classificar(658)).doReturn(listOf(pago(6808, "23082.24")))
        fun rateio(primeira: String) = whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any())).thenAnswer {
            val total = it.getArgument<BigDecimal>(1)
            listOf(br.andrew.sap.model.payment.PaymentDueDates(BigDecimal(primeira), LocalDate.of(2027, 1, 15)),
                br.andrew.sap.model.payment.PaymentDueDates(total.subtract(BigDecimal(primeira)), LocalDate.of(2027, 2, 15)))
        }
        rateio("500.00")
        val pedido = confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0))))
        rateio("400.00")

        val erro = assertThrows<PreviaDivergenteException> { service.executar(pedido, vendedor) }

        assertEquals(pedido.previaEsperada!!.diferencaTotal, erro.previa.diferencaTotal)
        assertEquals(listOf("400.00", "344.47"), erro.previa.boletosEmitir.map { it.valor.toPlainString() })
        verify(batch, never()).run(any<BatchList>())

        service.executar(confirmado(PedidoTroca("658", listOf(), listOf(produto(10.0)))), vendedor)
        verify(batch).run(any<BatchList>())
    }

    @Test
    fun `quantidade malformada, nao finita ou enorme vira erro da previa e nunca excecao`() {
        carrega(contrato())
        val recebidos = listOf("abc", "NaN", "Infinity", "1d", "", "10000000.01").map { q -> produto(1.0).also { it.Quantity = q } }
        val saidas = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e12)
        val pedidos = recebidos.map { PedidoTroca("658", listOf(), listOf(it)) } +
            saidas.map { PedidoTroca("658", listOf(ItemTroca("A", it, 52.91)), listOf()) } +
            listOf(PedidoTroca("658", listOf(ItemTroca("A", Double.NaN, 52.91)), listOf(produto(10.0))))

        pedidos.forEach { pedido ->
            val previa = service.previa(pedido, vendedor)
            assertFalse(previa.podeConfirmar)
            assertTrue(previa.erros.any { it.contains("é inválida") && it.contains("maior que zero") }, previa.erros.toString())
            assertThrows<IllegalStateException> { service.executar(pedido, vendedor) }
        }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `quantidade invalida de um lado nao impede o calculo do outro na previa`() {
        carrega(contrato())
        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", Double.NaN, 52.91)), listOf(produto(10.0))), vendedor)
        assertEquals(1, previa.erros.size, previa.erros.toString())
        assertEquals(0, BigDecimal("10").compareTo(previa.quantidadeAdicionada))
        assertEquals(0, BigDecimal.ZERO.compareTo(previa.quantidadeRemovida))
    }

    @Test
    fun `frete digitado nao finito ou enorme e recusado sem excecao`() {
        carrega(contrato())
        listOf(Double.NaN, Double.POSITIVE_INFINITY, 2e6).forEach { f ->
            val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(10.0)), freteManualPorUnidade = f), vendedor)
            assertFalse(previa.podeConfirmar)
            assertTrue(previa.erros.any { it.contains("frete digitado") && it.contains("inválido") }, previa.erros.toString())
        }
    }

    @Test
    fun `quantidade com virgula e notacao cientifica valida continuam aceitas`() {
        carrega(contrato())
        val previa = service.previa(PedidoTroca("658", listOf(), listOf(produto(1.0).also { it.Quantity = "1e1" })), vendedor)
        assertTrue(previa.erros.none { it.contains("inválida") }, previa.erros.toString())
        assertEquals(0, BigDecimal("10").compareTo(previa.quantidadeAdicionada))
    }

    @Test
    fun `adiantamento devolvido pelo valor exato com outro vencimento diverge`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(pago(1, "1178.20"), boleto(2, "589.10", "20270105")))
        documentos(1, 2)
        val pedido = confirmado(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()))
        // mesmo adiantamento, mesmo valor, outro vencimento: sem residual, so o vencimento denuncia
        whenever(classificacao.classificar(658)).doReturn(listOf(pago(1, "1178.20"), boleto(2, "589.10", "20270120")))

        val erro = assertThrows<PreviaDivergenteException> { service.executar(pedido, vendedor) }

        assertEquals("itens, adiantamentos, vencimentos ou liberações da troca", erro.motivo)
        assertTrue(erro.previa.boletosEmitir.isEmpty())
        assertEquals("2027-01-20", erro.previa.boletosCancelar.single().vencimento)
        verify(batch, never()).run(any<BatchList>())
    }

    /** Adiantamentos do contrato com o U_vencimento_original que uma troca anterior gravou (nulo = nunca renegociado). */
    private fun documentosRenegociados(vararg docs: Pair<Int, String?>) {
        whenever(originais.consultar(any())).thenAnswer { call ->
            val valores = docs.toMap()
            call.getArgument<List<Int>>(0).associateWith { id ->
                val original = valores[id]?.let { LocalDate.parse(it.take(10)) }
                val advance = adiantamentos.getByContratoVendaFutura(658).firstOrNull { it.docEntry == id }
                VencimentosOriginaisService.DocumentoHana(id, "C0001", BigDecimal(advance?.DocTotal ?: "1767.30"),
                    LocalDate.parse(advance?.DocDueDate?.take(10) ?: "2027-01-15"), 2, original)
            }
        }
        whenever(adiantamentos.getByContratoVendaFutura(any(), any())).doReturn(docs.map { (id, original) ->
            val json = OData().mapper.writeValueAsString(Document("C0001", "2027-01-01", listOf(), "2").also { it.docEntry = id; it.DocTotal = "1767.30" })
            assertFalse(json.contains("U_vencimento_original"), json)
            OData(linkedMapOf("value" to json)).tryGetValue<Document>().also {
                it.DocTotal = "1767.30"
                it.docEntry = id
            }
        })
    }

    @Test
    fun `segunda troca depois de renegociar mantem o vencimento original vencido no residual`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        // a primeira troca renegociou o boleto de 06/12 para 15/01 com liberacao
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270115")))
        documentosRenegociados(2 to "2026-12-06T00:00:00Z")
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())

        val previa = service.previa(pedido, vendedor)

        assertTrue(previa.podeConfirmar, previa.toString())
        assertTrue(previa.liberacoesNecessarias.isEmpty(), "15/01 ainda vale: a troca nao pede nova data")
        assertEquals("2027-01-15", previa.boletosEmitir.single().vencimento)
        assertEquals("2026-12-06", previa.boletosEmitir.single().vencimentoOriginal)

        service.executar(confirmado(pedido), vendedor)
        val emitido = gravado().last().payload as Document
        assertEquals("2026-12-06", emitido.U_vencimento_original)
    }

    @Test
    fun `renegociado e vencido de novo - nova data da liberacao e o original mais antigo, nao o renegociado`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20261210")))
        documentosRenegociados(2 to "2026-12-06")
        val n = nonce(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, LocalDate.of(2027, 2, 1))

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf(), liberacoes = listOf(n)), vendedor)

        assertTrue(previa.podeConfirmar, previa.toString())
        assertEquals("2027-02-01", previa.boletosEmitir.single().vencimento)
        assertEquals("2026-12-06", previa.boletosEmitir.single().vencimentoOriginal)
    }

    @Test
    fun `varios devolvidos - o original mais antigo entre renegociados e vencimentos`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "300.00", "20270120"), boleto(3, "400.00", "20270115")))
        documentosRenegociados(2 to null, 3 to "2026-11-20")

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)

        assertTrue(previa.podeConfirmar, previa.toString())
        assertEquals("2027-01-15", previa.boletosEmitir.single().vencimento)
        assertEquals("2026-11-20", previa.boletosEmitir.single().vencimentoOriginal)
    }

    @Test
    fun `sem renegociacao anterior o residual continua sem vencimento original`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270115")))
        documentosRenegociados(2 to null)

        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)

        assertEquals("2027-01-15", previa.boletosEmitir.single().vencimento)
        assertNull(previa.boletosEmitir.single().vencimentoOriginal)
    }
    @Test
    fun `falha no HANA bloqueia emissao residual que precisa preservar historico`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270115")))
        documentos(2)
        whenever(originais.consultar(any())).thenThrow(IllegalStateException("offline"))
        val pedido = PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf())
        val previa = service.previa(pedido, vendedor)
        assertFalse(previa.podeConfirmar)
        assertTrue(previa.erros.any { it.contains("vencimentos originais") })
        assertThrows<IllegalStateException> { service.executar(pedido, vendedor) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `sem residual a troca nao consulta HANA e continua mesmo se gateway falhar`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        // O abatimento exato consome os adiantamentos cancelados, sem emitir ODPI substituto.
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270115")))
        whenever(originais.consultar(any())).thenThrow(IllegalStateException("gateway offline"))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "589.10", "20270115")))
        whenever(adiantamentos.getByContratoVendaFutura(any(), any())).doReturn(listOf(
            Document("C0001", "2027-01-15", listOf(), "2").also { it.docEntry = 2; it.DocTotal = "589.10" }))
        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)
        assertTrue(previa.podeConfirmar, previa.toString())
        assertTrue(previa.boletosEmitir.isEmpty())
        verify(originais, never()).consultar(any())
    }

    @Test
    fun `HANA que aponta para outra empresa bloqueia a troca`() {
        carrega(contrato(qtd = 30.0, frete = 180.0))
        whenever(classificacao.classificar(658)).doReturn(listOf(boleto(2, "1767.30", "20270115")))
        documentosRenegociados(2 to "2026-12-06")
        whenever(originais.consultar(any())).thenReturn(mapOf(2 to VencimentosOriginaisService.DocumentoHana(
            2, "OTHER", BigDecimal("1767.30"), LocalDate.of(2027, 1, 15), 2, LocalDate.of(2026, 12, 6))))
        whenever(adiantamentos.getByContratoVendaFutura(any(), any())).doReturn(listOf(
            Document("C0001", "2027-01-15", listOf(), "2").also { it.docEntry = 2; it.DocTotal = "1767.30" }))
        val previa = service.previa(PedidoTroca("658", listOf(ItemTroca("A", 10.0, 52.91)), listOf()), vendedor)
        assertFalse(previa.podeConfirmar)
        assertTrue(previa.erros.any { it.contains("Service Layer e HANA") })
    }

}
