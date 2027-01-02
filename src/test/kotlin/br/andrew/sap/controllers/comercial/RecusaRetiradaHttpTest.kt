package br.andrew.sap.controllers.comercial

import br.andrew.sap.controllers.documents.QuotationsController
import br.andrew.sap.controllers.handler.ControllerAdviceExceptionHandler
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.cadastro.Regiao
import br.andrew.sap.model.sap.partner.AddresType
import br.andrew.sap.model.sap.partner.Address
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.comercial.PedidoRecusadoException
import br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.EncerramentoContratoService
import br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.comercial.operacao.RedisOperacaoStore
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.logistica.RegiaoService
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.times
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/** Recusa de negocio da retirada: 4xx com a mensagem, sem chegar na cotacao. Antes saia 500 e alertava no Telegram. */
class RecusaRetiradaHttpTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val pedidos = mock<OrdersService>()
    private val adiantamentos = mock<DownPaymentService>()
    private val cotacoes = mock<QuotationsController>()
    private val regioes = mock<RegiaoService>()
    private val parceiros = mock<BusinessPartnersService>()
    private val saldo = mock<SaldoContratoVendaFuturaService>()
    private val bloqueio = mock<BloqueioDecisaoContrato>()
    private val encerramento = mock<EncerramentoContratoService>()
    private val telegram = mock<TelegramRequestService>()
    private val trava = TravaContratoVendaFutura(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java), true)
    private val store = RedisOperacaoStore(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java))
    private val odbc = mock<OdbcClient>()
    private val cotacoesSap = mock<QuotationsService>()
    private val historico = mock<HistoricoContratoService>()
    private val controller = ContratoVendaFuturaController(contratos, mock(), mock(), mock(), mock(), adiantamentos,
        mock(), pedidos, mock(), mock(), mock(), mock(), 9, cotacoes, FreteContratoService(regioes, mock(), parceiros), mock(), mock()).also {
        it.travaContrato = trava
        it.saldoContrato = saldo
        it.bloqueioDecisao = bloqueio
        it.encerramentoContrato = encerramento
        it.classificacaoAdiantamentos = mock()
        it.historico = historico
        it.retiradaComChave = RetiradaComChave(store, odbc, cotacoesSap)
    }
    private val mvc = MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(VendaFuturaStatusHandler(), ContratoOcupadoHandler(),
            ControllerAdviceExceptionHandler(mock(), telegram, mock())).build()
    private val vendedor = User("7", "Vendedor", UserOriginEnum.SalePerson, "v", "", "", listOf(2), listOf("vendedor"))

    init {
        carrega(contrato())
        whenever(adiantamentos.getByContratoVendaFutura(any(), any())).thenReturn(listOf())
        endereco("FAZENDA", 20)
        whenever(regioes.getTodas(anyOrNull())).thenReturn(listOf(Regiao().also { it.Code = "R1"; it.U_Filial = 2; it.U_Ativa = "1" }))
    }

    private fun contrato() = Contrato(10, "C1", mutableListOf(Item("A", "Produto", 10.0, 5.0, 10.0, 0.0, 0.0, "SC").also { it.LineId = 0 }),
        7, "Cliente", 2).also { it.DocEntry = 690; it.U_Localidade = 36 }

    private fun carrega(vararg c: Contrato) {
        whenever(contratos.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(c.toList()))))
    }

    private fun endereco(nome: String, localidade: Int?) = enderecos(nome to localidade)
    private fun enderecos(vararg todos: Pair<String, Int?>) {
        val json = OData().mapper.writeValueAsString(BusinessPartner().also {
            it.setAddresses(todos.map { (nome, localidade) ->
                Address().also { a -> a.addressName = nome; a.addressType = AddresType.bo_ShipTo; a.U_Localidade = localidade } })
        })
        whenever(parceiros.getById("'C1'")).thenReturn(OData(linkedMapOf("value" to json)))
    }

    private fun recusa(codigo: Int, trecho: String, shipTo: String = "FAZENDA") {
        mvc.perform(post("/contrato-venda-futura/pedido-retirada").principal(vendedor).contentType(MediaType.APPLICATION_JSON)
            .content("""{"docEntryVendaFutura":690,"itensRetirada":[{"itemCode":"A","quantidade":1,"LineId":0}],"shipToCode":"$shipTo"}"""))
            .andExpect(status().`is`(codigo))
            .andExpect(jsonPath("$.mensagem", containsString(trecho)))
        verifyNoInteractions(cotacoes)
        if (codigo < 500) verifyNoInteractions(telegram) else verify(telegram).send(any(), any())
    }

    @Test fun `baixa com spread sem ser admin - 403 sem alerta`() {
        listOf(get("/contrato-venda-futura/pendentes-baixa/690"), post("/contrato-venda-futura/baixar-com-spread/5")
            .contentType(MediaType.APPLICATION_JSON).content("""{"spread":0.05}""")).forEach {
            mvc.perform(it.principal(vendedor)).andExpect(status().isForbidden)
                .andExpect(jsonPath("$.mensagem", containsString("não tem permissão")))
        }
        verifyNoInteractions(telegram)
    }

    @Test fun `titulo vencido ha mais de 3 dias - 409`() {
        whenever(contratos.temTituloVencidoNoContrato(any(), any())).thenReturn(true)
        recusa(409, "vencido há mais de 3 dias")
    }

    @Test fun `contrato a espera de decisao - 409 antes de reabrir ou conferir saldo`() {
        whenever(bloqueio.exigirLiberado(690)).thenThrow(SituacaoRecusadaException(BloqueioDecisaoContrato.MENSAGEM))
        recusa(409, "aguardando decisão sobre a devolução; procure o financeiro")
        verifyNoInteractions(saldo)
    }

    @Test fun `encerrar pela rota antiga - recusa da regra e contrato ocupado sao 409 sem alerta, falha tecnica segue 500`() {
        whenever(contratos.getById(690)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato()))))
        val rota = { mvc.perform(get("/contrato-venda-futura/encerrar/690").principal(vendedor)) }
        val mensagem = BloqueioDecisaoContrato.MENSAGEM + "."
        whenever(encerramento.executar(any(), any(), any())).thenThrow(OperacaoNaoGravadaException(mensagem, SituacaoRecusadaException(mensagem)))
        rota().andExpect(status().isConflict).andExpect(jsonPath("$.mensagem").value(mensagem))
        val ocupado = "Outra operação deste contrato está em andamento"
        doThrow(OperacaoNaoGravadaException(ocupado, ContratoOcupadoException(ocupado))).whenever(encerramento).executar(any(), any(), any())
        rota().andExpect(status().isConflict).andExpect(jsonPath("$.mensagem").value(ocupado))
        verifyNoInteractions(telegram)
        doThrow(OperacaoNaoGravadaException("odbc fora", IllegalStateException("odbc fora"))).whenever(encerramento).executar(any(), any(), any())
        rota().andExpect(status().isInternalServerError)
        verify(telegram).send(any(), any())
    }

    @Test fun `endereco que nao e do cliente - 400`() = recusa(400, "INEXISTENTE não encontrado", shipTo = "INEXISTENTE")

    @Test fun `endereco fora da regiao do contrato - 400`() = recusa(400, "fora da região R1")

    @Test fun `endereco sem localidade cadastrada - 409`() {
        endereco("FAZENDA", null)
        recusa(409, "localidade cadastrada")
    }

    @Test fun `filial sem regiao de frete ativa - 409`() {
        whenever(regioes.getTodas(anyOrNull())).thenReturn(listOf())
        recusa(409, "região de frete ativa")
    }

    @Test fun `quantidade invalida - 400, contrato encerrado - 409`() {
        whenever(saldo.validarRetirada(any(), any())).thenThrow(PedidoRecusadoException("disponível 0"))
        recusa(400, "disponível 0")
        whenever(saldo.exigirNaoEncerrado(any())).thenThrow(SituacaoRecusadaException("O contrato está cancelado"))
        recusa(409, "cancelado")
    }

    @Test fun `consulta de inadimplencia nao publicada no SAP e falha tecnica - 500 com alerta`() {
        whenever(contratos.temTituloVencidoNoContrato(any(), any())).thenThrow(IllegalStateException("não está publicada no SAP"))
        recusa(500, "não está publicada")
    }

    @Test fun `saldo sem valor e falha tecnica - 500 com alerta`() {
        whenever(saldo.validarRetirada(any(), any())).thenThrow(IllegalArgumentException("Saldo do contrato sem valor"))
        recusa(500, "sem valor")
    }

    @Test fun `contrato inexistente - 404`() {
        carrega()
        recusa(404, "não foi encontrado")
    }

    @Test fun `contrato ocupado continua 409 com a mensagem da trava`() {
        trava.executar(690) {
            mvc.perform(post("/contrato-venda-futura/pedido-retirada").principal(vendedor).contentType(MediaType.APPLICATION_JSON)
                .content("""{"docEntryVendaFutura":690,"itensRetirada":[]}"""))
                .andExpect(status().isConflict).andExpect(jsonPath("$.message", containsString("em andamento")))
        }
    }

    @Test fun `sem endereco no pedido a cotacao leva o da localidade do contrato, mesmo nao sendo o primeiro`() {
        enderecos("FORA DA REGIAO" to 20, "FAZENDA" to 36)
        whenever(pedidos.getById(10)).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"C1","BPL_IDAssignedToInvoice":"2","DocumentLines":[{"ItemCode":"A","Quantity":"5"}]}""")))
        whenever(cotacoes.saveForAngularSobTrava(any(), any(), any(), any())).thenReturn(org.springframework.http.ResponseEntity.noContent().build())
        controller.pedidoRetirada(br.andrew.sap.model.sap.documents.futura.PedidoRetirada(690,
            listOf(br.andrew.sap.model.sap.documents.futura.ItemRetirada("A", 1.0, 0))), vendedor)
        verify(cotacoes).saveForAngularSobTrava(org.mockito.kotlin.argThat { shipToCode == "FAZENDA" }, any(), any(), any())
    }

    @Test fun `erro ao gravar a cotacao nao vira recusa`() {
        endereco("FAZENDA", 36)
        whenever(pedidos.getById(10)).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"C1","BPL_IDAssignedToInvoice":"2","DocumentLines":[{"ItemCode":"A","Quantity":"5"}]}""")))
        whenever(cotacoes.saveForAngularSobTrava(any(), any(), any(), any())).thenThrow(IllegalStateException("resposta perdida"))
        val pedido = br.andrew.sap.model.sap.documents.futura.PedidoRetirada(690,
            listOf(br.andrew.sap.model.sap.documents.futura.ItemRetirada("A", 1.0, 0)), "FAZENDA")
        val erro = assertThrows<IllegalStateException> { controller.pedidoRetirada(pedido, vendedor) }
        assertEquals("resposta perdida", erro.message)
    }

    @Test fun `pedido repetido com a mesma chave devolve a mesma cotacao sem conferir o saldo nem gravar de novo`() {
        endereco("FAZENDA", 36)
        whenever(pedidos.getById(10)).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"C1","BPL_IDAssignedToInvoice":"2","DocumentLines":[{"ItemCode":"A","Quantity":"5"}]}""")))
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(mapOf("Cotacao" to 500, "Autorizacao" to 3))))
        val json = """{"CardCode":"C1","DocEntry":501,"DocNum":"9001","BPL_IDAssignedToInvoice":"2","DocumentLines":[]}"""
        val salva = OData(linkedMapOf("value" to json))
        whenever(cotacoesSap.getById(501)).thenReturn(salva)
        whenever(cotacoes.saveForAngularSobTrava(any(), any(), any(), any())).thenAnswer {
            it.getArgument<() -> Unit>(2).invoke()
            org.springframework.http.ResponseEntity.ok<Any>(salva.tryGetValue<br.andrew.sap.model.sap.documents.base.Document>())
        }
        val envio = { quantidade: Int -> mvc.perform(post("/contrato-venda-futura/pedido-retirada").principal(vendedor)
            .contentType(MediaType.APPLICATION_JSON).content("""{"docEntryVendaFutura":690,"chave":"3f2b8c1e-5a47-4d0b-9c66-0e7d1a2b3c4d","dataEntrega":"2026-12-24T03:00:00.000Z","shipToCode":"FAZENDA",
                "itensRetirada":[{"itemCode":"A","quantidade":$quantidade,"LineId":0}]}""")) }

        // a recusa nao fica guardada: a mesma chave e os mesmos itens entram quando o motivo acaba
        doThrow(PedidoRecusadoException("disponível 0")).doNothing().whenever(saldo).validarRetirada(any(), any())
        envio(1).andExpect(status().isBadRequest)
        envio(1).andExpect(status().isOk).andExpect(jsonPath("$.DocEntry").value(501))
        whenever(saldo.validarRetirada(any(), any())).thenThrow(PedidoRecusadoException("disponível 0"))
        envio(1).andExpect(status().isOk).andExpect(jsonPath("$.DocEntry").value(501))
        envio(2).andExpect(status().isConflict).andExpect(jsonPath("$.mensagem", containsString("outros itens")))

        verify(cotacoes, times(1)).saveForAngularSobTrava(any(), any(), any(), any())
        verify(historico, times(1)).registrar(any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test fun `gravacao sem resposta com chave - 409 com o codigo de resultado incerto`() {
        endereco("FAZENDA", 36)
        whenever(pedidos.getById(10)).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"C1","BPL_IDAssignedToInvoice":"2","DocumentLines":[{"ItemCode":"A","Quantity":"5"}]}""")))
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(mapOf("Cotacao" to 500, "Autorizacao" to 3))))
        whenever(cotacoes.saveForAngularSobTrava(any(), any(), any(), any())).thenAnswer {
            it.getArgument<() -> Unit>(2).invoke()
            throw IllegalStateException("resposta perdida")
        }
        mvc.perform(post("/contrato-venda-futura/pedido-retirada").principal(vendedor).contentType(MediaType.APPLICATION_JSON)
            .content("""{"docEntryVendaFutura":690,"chave":"chave-0002","shipToCode":"FAZENDA","itensRetirada":[{"itemCode":"A","quantidade":1,"LineId":0}]}"""))
            .andExpect(status().isConflict).andExpect(jsonPath("$.codigo").value("RESULTADO_INCERTO"))
        verifyNoInteractions(telegram)
    }
}
