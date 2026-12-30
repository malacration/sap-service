package br.andrew.sap.controllers.comercial

import br.andrew.sap.controllers.documents.QuotationsController
import br.andrew.sap.offline.OfflineQuotationController
import br.andrew.sap.offline.OfflineQuotationService
import br.andrew.sap.offline.OfflineQuotationStatus
import br.andrew.sap.offline.OfflineQuotationSyncResponse
import br.andrew.sap.controllers.documents.OrderSalesController
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.autorizacao.AutorizacaoService
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.cadastro.Regiao
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.futura.PedidoRetirada
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EmissaoAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.EncerramentoContratoService
import br.andrew.sap.services.comercial.PreviaEmissaoNoPrazo
import br.andrew.sap.services.comercial.PreviaEncerramentoNoPrazo
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoStore
import br.andrew.sap.services.comercial.troca.TrocaContratoService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import br.andrew.sap.controllers.handler.ControllerAdviceExceptionHandler
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal

/** Contrato 1: vendedor 7, filial 2. Notas: 1 do contrato 1, 5 e 6 sem contrato, 7 do contrato 1 ja devolvida. */
class AcessoContratoVendaFuturaTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val encerramento = mock<EncerramentoContratoService>()
    private val emissao = mock<EmissaoAdiantamentoVendaFuturaService>()
    private val operacoes = mock<ExecutorOperacoesVendaFutura>()
    private val store = mock<OperacaoStore>()
    private val notas = mock<InvoiceService>()
    private val conciliacoes = mock<InternalReconciliationsService>()
    private val emitir = EmissaoAdiantamentosOperacaoController(emissao, contratos, operacoes, store)
    private val encerrar = EncerramentoContratoController(encerramento, contratos, operacoes, PreviaEncerramentoNoPrazo(encerramento))
    private val troca = mock<TrocaContratoService>()
    private val cotacoes = mock<QuotationsController>()
    private val frete = mock<FreteContratoService>()
    private val saldo = mock<SaldoContratoVendaFuturaService>()
    private val bloqueio = mock<BloqueioDecisaoContrato>()
    private val devolucoes = mock<ConciliacaoDevolucaoEntregaService>()
    private val trava = TravaContratoVendaFutura(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java), true)
    private val controller = ContratoVendaFuturaController(contratos, mock(), notas, mock(), mock(), mock(),
        conciliacoes, mock(), mock(), mock(), mock(), mock(), 9, cotacoes, frete, mock(), mock()).also {
        it.encerramentoContrato = encerramento
        it.emissaoAdiantamento = emissao
        it.travaContrato = trava
        it.bloqueioDecisao = bloqueio
        it.conciliacaoDevolucaoEntrega = devolucoes
        it.saldoContrato = saldo
        it.retiradaComChave = RetiradaComChave(mock(), mock(), mock())
    }
    private val trocar = TrocaContratoController(troca, contratos, br.andrew.sap.services.comercial.leiturasDeTeste())
    private val previaEmissao = PreviaAdiantamentoController(PreviaEmissaoNoPrazo(emissao), contratos)
    private val liberacoes = mock<LiberacaoContratoService>()
    private val liberar = LiberacaoContratoController(liberacoes, contratos)

    init {
        val contrato = Contrato(10, "C1", mutableListOf(), 7, "Cliente", 2).also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(contratos.getById("1")).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(contratos.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(contrato)))))
        whenever(frete.regiaoVigente(2)).thenReturn(Regiao().also { it.Code = "R1" })
        nota(1, contrato = 1)
        nota(5, contrato = null)
        nota(6, contrato = 0)
        nota(7, contrato = 1, estornada = 1)
        whenever(devolucoes.temDevolucaoAtiva(7)).thenReturn(true)
        whenever(conciliacoes.reconciliacaoByDocument(any<Int>(), eq(13))).thenReturn(listOf(RecomNum(55)))
    }

    private fun nota(docEntry: Int, contrato: Int?, estornada: Int = 0) {
        val nota = Invoice("C1", "2026-12-22", listOf(), "2").also { it.U_venda_futura = contrato; it.U_vf_estornada = estornada }
        whenever(notas.getById(docEntry)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota))))
    }

    private fun nadaGravadoNaNota() {
        verify(notas, never()).update(any(), any())
        verifyNoInteractions(conciliacoes)
    }

    private fun usuario(id: String, papel: String, vararg filiais: Int, origem: UserOriginEnum = UserOriginEnum.SalePerson) =
        User(id, "Fulano", origem, "f", "", "", filiais.toList(), listOf(papel))

    private val admin = usuario("99", "admin", origem = UserOriginEnum.EmployeesInfo)
    private val dono = usuario("7", "vendedor")
    private val adminDaFilial = usuario("8", "vendedor_admin", 2)
    private val financeiroDaFilial = usuario("9", "vf_adiantamento", 2, origem = UserOriginEnum.EmployeesInfo)
    private val semAcesso = mapOf(
        "outro vendedor da filial" to usuario("8", "vendedor", 2),
        "vendedor_admin de outra filial" to usuario("8", "vendedor_admin", 4),
        "financeiro de outra filial" to usuario("9", "vf_adiantamento", 4, origem = UserOriginEnum.EmployeesInfo),
        "cobranca da filial" to usuario("9", "cobranca", 2, origem = UserOriginEnum.EmployeesInfo),
        "colaborador com o mesmo numero do vendedor" to usuario("7", "vendedor", 2, origem = UserOriginEnum.EmployeesInfo),
        "dono sem papel de vendedor" to usuario("7", "vf_devolucao_entrega", 2),
    )

    private fun recusa(quem: String, chamada: () -> Unit) =
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException>(quem) { chamada() }.statusCode, quem)

    @Test fun `encerrar - admin, dono e vendedor_admin da filial passam`() {
        listOf(admin, dono, adminDaFilial).forEach { u ->
            assertDoesNotThrow { encerrar.previa(1, u) }
            assertDoesNotThrow { controller.encerrar(1, u) }
        }
        verify(encerramento, times(3)).previa(1)
        verify(encerramento, times(3)).executar(eq(1), any(), eq(false))
    }

    @Test fun `encerrar - os demais recebem 403 nas quatro rotas e nada e chamado`() {
        (semAcesso + ("financeiro da filial" to financeiroDaFilial)).forEach { (quem, u) ->
            recusa(quem) { encerrar.previa(1, u) }
            recusa(quem) { encerrar.encerrar(1, u) }
            recusa(quem) { encerrar.operacao(1, "x", u) }
            recusa(quem) { controller.encerrar(1, u) }
        }
        verifyNoInteractions(encerramento, operacoes)
    }

    @Test fun `vendedor_admin dono do contrato encerra mesmo fora da filial`() {
        assertDoesNotThrow { encerrar.previa(1, usuario("7", "vendedor_admin", 4)) }
    }

    @Test fun `emitir boletos pela rota antiga - admin, dono, vendedor_admin e financeiro da filial`() {
        listOf(admin, dono, adminDaFilial, financeiroDaFilial).forEach { controller.emitirBoleto(1, BigDecimal.TEN, it) }
        verify(emissao, times(4)).emitir(eq(1), eq(BigDecimal.TEN), anyOrNull())
    }

    @Test fun `emitir boletos pela rota antiga - os demais recebem 403 e nada e emitido`() {
        semAcesso.forEach { (quem, u) -> recusa(quem) { controller.emitirBoleto(1, null, u) } }
        verifyNoInteractions(emissao)
    }

    @Test fun `cancelar conciliacao pela rota antiga - admin, dono e vendedor_admin da filial do contrato da nota`() {
        listOf(admin, dono, adminDaFilial).forEach { assertEquals(55, controller.devolver(1, it).single().ReconNum) }
        verify(notas, times(3)).update(eq("{ \"U_conciliar_automatico\" : \"0\", \"U_vf_estornada\" : \"1\"}"), eq("1"))
        verify(conciliacoes, times(3)).serviceCancel(eq("{ \"InternalReconciliationParams\": { \"ReconNum\": \"55\"} }"))
    }

    @Test fun `cancelar conciliacao pela rota antiga - os demais recebem 403 e nada e gravado`() {
        (semAcesso + ("financeiro da filial" to financeiroDaFilial) + ("devolucao da filial" to usuario("9", "vf_devolucao_entrega", 2)))
            .forEach { (quem, u) -> recusa(quem) { controller.devolver(1, u) } }
        nadaGravadoNaNota()
    }

    @Test fun `cancelar conciliacao de nota sem contrato - so o admin`() {
        listOf(5, 6).forEach { id -> listOf(dono, adminDaFilial).forEach { recusa("nota $id") { controller.devolver(id, it) } } }
        nadaGravadoNaNota()
        assertEquals(55, controller.devolver(5, admin).single().ReconNum)
    }

    @Test fun `cancelar conciliacao de nota ja devolvida para sem mexer, ate para o admin`() {
        assertThrows<Exception> { controller.devolver(7, admin) }
        nadaGravadoNaNota()
    }

    /** A marca entra antes do cancelamento: se ele falha, a nota fica marcada e ainda conciliada com a reclassificacao. */
    @Test fun `cancelamento que falhou depois da marca pode ser repetido, sem ser admin`() {
        whenever(notas.update(any(), eq("1"))).thenAnswer { nota(1, contrato = 1, estornada = 1); OData() }
        whenever(conciliacoes.contrapartidasReconciliacao(1, 13)).thenReturn(listOf(30))
        doThrow(IllegalStateException("periodo fechado")).doNothing().whenever(conciliacoes).serviceCancel(any())
        assertEquals("periodo fechado", assertThrows<IllegalStateException> { controller.devolver(1, dono) }.message)

        assertEquals(55, controller.devolver(1, dono).single().ReconNum)
        verify(conciliacoes, times(2)).serviceCancel(eq("{ \"InternalReconciliationParams\": { \"ReconNum\": \"55\"} }"))

        // o cancelamento entrou e so a resposta se perdeu: nao ha o que cancelar, e a mensagem manda seguir no SAP
        whenever(conciliacoes.contrapartidasReconciliacao(1, 13)).thenReturn(emptyList())
        whenever(conciliacoes.reconciliacaoByDocument(1, 13)).thenReturn(emptyList())
        assertTrue("proceda com a devolução no SAP" in assertThrows<Exception> { controller.devolver(1, dono) }.message!!)
        verify(conciliacoes, times(2)).serviceCancel(any())
    }

    @Test fun `nota marcada e conciliada com devolucao avulsa ou pagamento nao e mexida`() {
        nota(8, contrato = 1, estornada = 1)
        listOf(listOf(14), listOf(14, 30), listOf(24)).forEach { tipos ->
            whenever(conciliacoes.contrapartidasReconciliacao(8, 13)).thenReturn(tipos)
            assertTrue("já está marcada" in assertThrows<Exception>("$tipos") { controller.devolver(8, admin) }.message!!)
        }
        verify(notas, never()).update(any(), any())
        verify(conciliacoes, never()).serviceCancel(any())
    }

    @Test fun `nota marcada em contrato com devolucao sem documento base nao e mexida, ate para o admin`() {
        nota(8, contrato = 1, estornada = 1)
        whenever(conciliacoes.contrapartidasReconciliacao(8, 13)).thenReturn(listOf(30))
        whenever(devolucoes.temDevolucaoSemBase(1)).thenReturn(true)
        assertTrue("já está marcada" in assertThrows<Exception> { controller.devolver(8, admin) }.message!!)
        nadaGravadoNaNota()

        // so vale para a repeticao: a primeira vez, com a nota sem marca, continua como antes
        assertEquals(55, controller.devolver(1, dono).single().ReconNum)
    }

    /** Formas achadas em homologacao: a devolucao existe, a nota nunca foi marcada e a unica conciliacao dela e com a devolucao. */
    @Test fun `nota devolvida e nunca marcada nao tem a conciliacao com a devolucao cancelada`() {
        fun recusada(id: Int) = assertTrue("já tem devolução" in assertThrows<Exception>("$id") { controller.devolver(id, admin) }.message!!)
        // 275333 (contrato 700), 127205 e 127212 (72): devolucao copiada da nota e conciliada com ela
        listOf(275333, 127205, 127212).forEach { id ->
            nota(id, contrato = 1)
            whenever(devolucoes.temDevolucaoAtiva(id)).thenReturn(true)
            whenever(conciliacoes.contrapartidasReconciliacao(id, 13)).thenReturn(listOf(14))
            recusada(id)
        }
        // 129045 (contrato 100): devolucao sem documento base, so a conciliacao mostra que e desta nota
        nota(129045, contrato = 1)
        whenever(devolucoes.temDevolucaoSemBase(1)).thenReturn(true)
        whenever(conciliacoes.contrapartidasReconciliacao(129045, 13)).thenReturn(listOf(14))
        recusada(129045)
        whenever(conciliacoes.contrapartidasReconciliacao(129045, 13)).thenReturn(listOf(30, 14))
        recusada(129045)
        // sem contrato, pela mesma conferencia
        whenever(conciliacoes.contrapartidasReconciliacao(5, 13)).thenReturn(listOf(14))
        recusada(5)
        verify(notas, never()).update(any(), any())
        verify(conciliacoes, never()).serviceCancel(any())

        // as outras notas do mesmo contrato, conciliadas com a reclassificacao, continuam liberadas
        whenever(conciliacoes.contrapartidasReconciliacao(1, 13)).thenReturn(listOf(30))
        assertEquals(55, controller.devolver(1, dono).single().ReconNum)
    }

    @Test fun `cancelar conciliacao com o contrato ocupado para antes de ler a conciliacao`() {
        trava.executar(1) { assertThrows<ContratoOcupadoException> { controller.devolver(1, dono) } }
        nadaGravadoNaNota()
        assertEquals(55, controller.devolver(1, dono).single().ReconNum)
    }

    @Test fun `devolucao do portal ou troca de contrato entre a leitura e a trava nao tem a conciliacao cancelada`() {
        fun lida(contrato: Int, estornada: Int) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(
            Invoice("C1", "2026-12-22", listOf(), "2").also { it.U_venda_futura = contrato; it.U_vf_estornada = estornada })))
        whenever(devolucoes.temDevolucaoAtiva(9)).thenReturn(true)
        listOf(lida(1, 1) to "já está marcada", lida(2, 0) to "mudou de contrato").forEach { (depois, mensagem) ->
            whenever(notas.getById(9)).thenReturn(lida(1, 0), depois)
            assertTrue(mensagem in assertThrows<Exception>(mensagem) { controller.devolver(9, dono) }.message!!)
        }
        nadaGravadoNaNota()
    }

    @Test fun `emitir pela rota nova - os demais recebem 403 e nada e emitido`() {
        semAcesso.forEach { (quem, u) ->
            recusa(quem) { emitir.iniciar(1, PedidoEmissaoAssincrona("chave-12345", BigDecimal.TEN), u) }
            recusa(quem) { emitir.operacao(1, "x", u) }
        }
        verifyNoInteractions(emissao, operacoes, store)
    }

    /** Os da regra do encerramento passam; o financeiro (vf_adiantamento) so emite. */
    private val semMovimentacao = semAcesso + ("financeiro da filial" to financeiroDaFilial)

    @Test fun `troca - admin, dono e vendedor_admin da filial chegam ao servico, na previa e na gravacao`() {
        listOf(admin, dono, adminDaFilial).forEach { u ->
            trocar.previa(PedidoTroca("1"), u)
            trocar.troca(PedidoTroca("1"), u)
        }
        verify(troca, times(3)).previa(any(), any())
        verify(troca, times(3)).executar(any(), any())
    }

    @Test fun `troca - os demais recebem 403 na previa e na gravacao e o servico nao roda`() {
        semMovimentacao.forEach { (quem, u) ->
            recusa(quem) { trocar.previa(PedidoTroca("1"), u) }
            recusa(quem) { trocar.troca(PedidoTroca("1"), u) }
        }
        verifyNoInteractions(troca)
    }

    @Test fun `previa da emissao - admin, dono, vendedor_admin e financeiro da filial`() {
        listOf(admin, dono, adminDaFilial, financeiroDaFilial).forEach { previaEmissao.previa(1, it) }
        verify(emissao, times(4)).previa(1)
    }

    @Test fun `previa da emissao - os demais recebem 403 e nada e lido`() {
        semAcesso.forEach { (quem, u) -> recusa(quem) { previaEmissao.previa(1, u) } }
        verifyNoInteractions(emissao)
    }

    /** Fora da lista do VendaFuturaStatusHandler, o 403 sairia como 500 com alerta no Telegram. */
    @Test fun `previa da emissao e liberacao - a rota responde 403 com a mensagem`() {
        val telegram = mock<TelegramRequestService>()
        val mvc = MockMvcBuilders.standaloneSetup(previaEmissao, liberar)
            .setControllerAdvice(VendaFuturaStatusHandler(), ControllerAdviceExceptionHandler(mock(), telegram, mock())).build()
        semMovimentacao.forEach { (quem, u) ->
            val rotas = listOfNotNull(
                get("/contrato-venda-futura/1/previa-emissao-adiantamentos").takeIf { u !== financeiroDaFilial },
                post("/contrato-venda-futura/1/liberacao/solicitacao").contentType(MediaType.APPLICATION_JSON).content("{\"regra\":\"FRETE_TROCA\"}"),
                post("/contrato-venda-futura/1/liberacao").contentType(MediaType.APPLICATION_JSON).content("{\"regra\":\"FRETE_TROCA\",\"codigo\":\"1\"}"),
                delete("/contrato-venda-futura/1/liberacao/FRETE_TROCA"))
            rotas.forEach {
                val resposta = mvc.perform(it.principal(u)).andReturn().response
                assertEquals(403, resposta.status, quem)
                assertTrue("mensagem" in resposta.contentAsString, resposta.contentAsString)
            }
        }
        verifyNoInteractions(emissao, liberacoes, telegram)
    }

    @Test fun `liberacao da troca - admin, dono e vendedor_admin da filial pedem, trocam o codigo e cancelam`() {
        listOf(admin, dono, adminDaFilial).forEach { u ->
            liberar.solicitar(1, SolicitacaoLiberacaoDto("FRETE_TROCA"), u)
            liberar.trocarCodigo(1, TrocaCodigoDto("FRETE_TROCA", "123456"), u)
            liberar.cancelar(1, "FRETE_TROCA", u)
        }
        verify(liberacoes, times(3)).solicitar(eq(1), eq(2), eq("FRETE_TROCA"), anyOrNull(), any())
        verify(liberacoes, times(3)).trocarCodigo(eq(1), eq("FRETE_TROCA"), eq("123456"), any())
        verify(liberacoes, times(3)).cancelar(eq(1), eq("FRETE_TROCA"), any())
    }

    /** Passou do acesso quando chega a trava do contrato, a primeira coisa depois dele. */
    private val travaGerais = mock<TravaContratoVendaFutura>().also {
        whenever(it.executar<Any>(any(), any())).thenThrow(ContratoOcupadoException("ocupado"))
    }
    private val cotacoesSap = mock<QuotationsService>()
    private val pedidosSap = mock<OrdersService>()
    private val autorizacoes = mock<AutorizacaoService>()
    private val gerais = arrayOf(
        QuotationsController(cotacoesSap, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), autorizacoes, false)
            .also { it.travaContrato = travaGerais; it.contratosVendaFutura = contratos },
        OrderSalesController(pedidosSap, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), autorizacoes, mock(), false, false)
            .also { it.travaContrato = travaGerais; it.contratosVendaFutura = contratos })
    private val telegramGerais = mock<TelegramRequestService>()
    private val mvcGerais = MockMvcBuilders.standaloneSetup(*gerais).setControllerAdvice(AcessoContratoNegadoHandler(),
        VendaFuturaStatusHandler(), ControllerAdviceExceptionHandler(mock(), telegramGerais, mock())).build()

    private fun gravar(rota: String, contrato: Int?, u: User) = mvcGerais.perform(post(rota).principal(u).contentType(MediaType.APPLICATION_JSON)
        .content("""{"CardCode":"C1","DocumentLines":[],"BPL_IDAssignedToInvoice":"2","U_venda_futura":$contrato}""")).andReturn()

    private val rotasGerais = listOf("/quotation/angular", "/pedido-venda/angular")

    @Test fun `cotacao e pedido com contrato - os demais recebem 403 com a mensagem e nada e gravado nem alertado`() {
        rotasGerais.forEach { rota ->
            semMovimentacao.forEach { (quem, u) ->
                val resposta = gravar(rota, 1, u).response
                assertEquals(403, resposta.status, "$rota $quem")
                assertTrue("mensagem" in resposta.contentAsString, resposta.contentAsString)
            }
        }
        verifyNoInteractions(travaGerais, cotacoesSap, pedidosSap, autorizacoes, telegramGerais)
    }

    @Test fun `cotacao e pedido com contrato - admin, dono e vendedor_admin da filial chegam a trava`() {
        rotasGerais.forEach { rota ->
            listOf(admin, dono, adminDaFilial).forEach { assertTrue(gravar(rota, 1, it).resolvedException is ContratoOcupadoException, rota) }
        }
        verify(travaGerais, times(6)).executar<Any>(eq(1), any())
    }

    @Test fun `cotacao e pedido sem contrato nao passam pela conferencia`() {
        rotasGerais.forEach { rota ->
            listOf(null, 0).forEach { contrato ->
                val erro = gravar(rota, contrato, semAcesso.getValue("outro vendedor da filial")).resolvedException
                assertTrue(erro !is AcessoContratoNegadoException, "$rota $contrato: $erro")
            }
        }
        verify(contratos, never()).getById(any<Int>())
        verifyNoInteractions(travaGerais)
    }

    @Test fun `cotacao, pedido e envio offline recusados pela situacao do contrato respondem 409 com o motivo, sem gravar nem alertar`() {
        val livre = br.andrew.sap.services.comercial.travaLocal()
        val recusam = mock<AutorizacaoService>().also { whenever(it.exigirVendaPermitida(eq(1), any(), any(), any())).thenThrow(SituacaoRecusadaException("contrato parado")) }
        val envio = mock<OfflineQuotationService>().also { whenever(it.sync(any(), any())).thenThrow(SituacaoRecusadaException("contrato parado")) }
        val mvc = MockMvcBuilders.standaloneSetup(
            QuotationsController(cotacoesSap, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), recusam, false)
                .also { it.travaContrato = livre; it.contratosVendaFutura = contratos },
            OrderSalesController(pedidosSap, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), recusam, mock(), false, false)
                .also { it.travaContrato = livre; it.contratosVendaFutura = contratos },
            OfflineQuotationController(envio, contratos))
            .setControllerAdvice(VendaRecusadaPeloContratoHandler(), ControllerAdviceExceptionHandler(mock(), telegramGerais, mock())).build()
        val cotacao = """{"CardCode":"C1","DocumentLines":[],"BPL_IDAssignedToInvoice":"2","U_venda_futura":1}"""
        (rotasGerais.map { it to cotacao } + ("/offline/quotations/sync" to
            """{"transmissionId":"envio-0001","localId":"1","catalogId":null,"createdOfflineAt":null,"quotation":$cotacao}""")).forEach { (rota, corpo) ->
            val resposta = mvc.perform(post(rota).principal(admin).contentType(MediaType.APPLICATION_JSON).content(corpo)).andReturn().response
            assertEquals(409, resposta.status, rota)
            assertTrue("contrato parado" in resposta.contentAsString, resposta.contentAsString)
        }
        verifyNoInteractions(cotacoesSap, pedidosSap, telegramGerais)
    }

    private val offline = mock<OfflineQuotationService>().also {
        whenever(it.sync(any(), any())).thenReturn(OfflineQuotationSyncResponse("envio-0001", "1", OfflineQuotationStatus.CREATED))
    }
    private val mvcOffline = MockMvcBuilders.standaloneSetup(OfflineQuotationController(offline, contratos)).setControllerAdvice(
        AcessoContratoNegadoHandler(), ControllerAdviceExceptionHandler(mock(), telegramGerais, mock())).build()

    private fun sincronizar(contrato: Int?, u: User) = mvcOffline.perform(post("/offline/quotations/sync").principal(u)
        .contentType(MediaType.APPLICATION_JSON).content("""{"transmissionId":"envio-0001","localId":"1","catalogId":null,"createdOfflineAt":null,
            "quotation":{"CardCode":"C1","DocumentLines":[],"BPL_IDAssignedToInvoice":"2","U_venda_futura":$contrato}}""")).andReturn().response

    @Test fun `cotacao offline com contrato - os demais recebem 403 com a mensagem e nada e sincronizado`() {
        semMovimentacao.forEach { (quem, u) ->
            val resposta = sincronizar(1, u)
            assertEquals(403, resposta.status, quem)
            assertTrue("mensagem" in resposta.contentAsString, resposta.contentAsString)
        }
        verifyNoInteractions(offline, telegramGerais)
    }

    @Test fun `cotacao offline - admin, dono e vendedor_admin da filial sincronizam, e sem contrato qualquer um`() {
        listOf(admin, dono, adminDaFilial).forEach { assertEquals(200, sincronizar(1, it).status) }
        listOf(null, 0).forEach { assertEquals(200, sincronizar(it, semAcesso.getValue("outro vendedor da filial")).status) }
        verify(offline, times(5)).sync(any(), any())
    }

    private val retirada = PedidoRetirada(1, listOf(), null)

    @Test fun `retirada - admin, dono e vendedor_admin da filial passam do acesso`() {
        // para na primeira conferencia depois do acesso
        whenever(bloqueio.exigirLiberado(1)).thenThrow(SituacaoRecusadaException("parou aqui"))
        listOf(admin, dono, adminDaFilial).forEach { u ->
            assertEquals(HttpStatus.CONFLICT, assertThrows<ResponseStatusException> { controller.pedidoRetirada(retirada, u) }.statusCode)
        }
        verify(bloqueio, times(3)).exigirLiberado(1)
    }

    @Test fun `retirada - os demais recebem 403 antes de reabrir o contrato ou gravar a cotacao`() {
        semMovimentacao.forEach { (quem, u) -> recusa(quem) { controller.pedidoRetirada(retirada, u) } }
        verifyNoInteractions(bloqueio, saldo, cotacoes)
    }

    @Test fun `localidade - admin, dono e vendedor_admin da filial gravam`() {
        listOf(admin, dono, adminDaFilial).forEach { controller.atribuiLocalidade(1, 36, it) }
        verify(contratos, times(3)).update(eq(mapOf("U_Localidade" to 36, "U_RegiaoCode" to "R1")), eq("1"))
    }

    @Test fun `localidade - os demais recebem 403 e nada e gravado`() {
        semMovimentacao.forEach { (quem, u) -> recusa(quem) { controller.atribuiLocalidade(1, 36, u) } }
        verify(contratos, never()).update(any<Any>(), any())
        verifyNoInteractions(frete)
    }
}
