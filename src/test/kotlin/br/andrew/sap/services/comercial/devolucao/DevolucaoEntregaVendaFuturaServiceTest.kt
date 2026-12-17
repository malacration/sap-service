package br.andrew.sap.services.comercial.devolucao

import JournalEntry
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.producao.BatchStock
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import java.math.BigDecimal

class DevolucaoEntregaVendaFuturaServiceTest {

    private val invoices = mock<InvoiceService>()
    private val creditNotes = mock<CreditNotesService>()
    private val recons = mock<InternalReconciliationsService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val odbc = mock<OdbcClient>()
    private val trava = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>())
    private val service = DevolucaoEntregaVendaFuturaService(invoices, creditNotes, recons, estorno, conciliacao, trava, odbc)

    private val admin = User("1", "Ana", UserOriginEnum.SalePerson, "ana", "", "", listOf(), listOf("admin"))
    private val papelFilial2 = User("2", "Bia", UserOriginEnum.SalePerson, "bia", "", "", listOf(2), listOf("vf_devolucao_entrega"))
    private val outraFilial = User("3", "Caio", UserOriginEnum.SalePerson, "caio", "", "", listOf(4), listOf("vf_devolucao_entrega"))

    private fun odata(any: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(any)))

    private fun nota(lote: List<BatchStock> = listOf()) = Invoice("C1", null, listOf(
        Product("RACAO", "100", "50.00", 9).also { it.LineNum = 0; it.LineTotal = 5000.0; it.BatchNumbers = lote },
        Product("SAL", "10", "20.00", 9).also { it.LineNum = 1; it.LineTotal = 200.0 },
    ), "2").also {
        it.docEntry = 270040; it.docNum = "88001"; it.U_venda_futura = 658; it.U_entrega_vf = 1; it.DocTotal = "5200.00"
    }

    @BeforeEach
    fun base() {
        whenever(invoices.getById(270040)).doReturn(odata(nota()))
        whenever(estorno.apropriacoes(listOf(270040))).doReturn(listOf())
        whenever(conciliacao.vfetAtivo(any())).doReturn(1525641)
        whenever(recons.contrapartidasReconciliacao(270040, 13)).doReturn(listOf(30))
        whenever(recons.reconciliacaoEntre(270040, 13, 1525641, 30)).doReturn(listOf(RecomNum(900)))
        whenever(odbc.consultar(any(), any(), any())).doReturn(QueryResponse(rows = listOf(mapOf("Linha" to 0, "Devolvido" to 40))))
        whenever(creditNotes.get(any<Filter>())).doReturn(OData(linkedMapOf("value" to listOf<Any>())))
    }

    // ---------- fluxo antigo (/devolver) ----------

    @Test
    fun `liberar cancela so a conciliacao nota x VFET`() {
        val r = service.liberarParaDevolucao(270040, admin)
        assertEquals(900, r.single().ReconNum)
        verify(recons).serviceCancel(eq("{ \"InternalReconciliationParams\": { \"ReconNum\": \"900\"} }"))
        verify(recons, never()).reconciliacaoByDocument(any<Int>(), any())
        verify(invoices).update(eq("{ \"U_conciliar_automatico\" : \"0\", \"U_vf_estornada\" : \"1\"}"), eq("270040"))
    }

    @Test
    fun `liberar e emitir a devolucao vao para o historico do contrato`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        service.liberarParaDevolucao(270040, admin)
        val liberada = historico.linhas().single()
        assertEquals("CONCILIACAO_CANCELADA", liberada.U_Tipo)
        assertEquals("CONCILIACAO_CANCELADA-900-C658", liberada.Code)
        assertEquals("OINV", liberada.U_DocTipo)
        assertEquals(270040, liberada.U_DocEntry)
    }

    @Test
    fun `liberar sem conciliacao com o VFET ou com duas para sem mexer`() {
        whenever(recons.reconciliacaoEntre(270040, 13, 1525641, 30)).doReturn(listOf())
        assertThrows<IllegalStateException> { service.liberarParaDevolucao(270040, admin) }
        whenever(recons.reconciliacaoEntre(270040, 13, 1525641, 30)).doReturn(listOf(RecomNum(1), RecomNum(2)))
        assertThrows<IllegalStateException> { service.liberarParaDevolucao(270040, admin) }
        verify(recons, never()).serviceCancel(any())
        verify(invoices, never()).update(any<String>(), any())
    }

    @Test
    fun `liberar exige a filial da nota`() {
        assertThrows<IllegalArgumentException> { service.liberarParaDevolucao(270040, outraFilial) }
        verify(recons, never()).serviceCancel(any())
        assertEquals(900, service.liberarParaDevolucao(270040, papelFilial2).single().ReconNum)
    }

    @Test
    fun `liberar entrega apropriada para`() {
        whenever(estorno.apropriacoes(listOf(270040))).doReturn(listOf(nota()))
        assertThrows<EntregaApropriadaException> { service.liberarParaDevolucao(270040, admin) }
    }

    // ---------- previa ----------

    @Test
    fun `previa mostra entregue, devolvido e disponivel por linha`() {
        val p = service.previa(658, 270040, papelFilial2)
        assertTrue(p.bloqueios.isEmpty(), p.bloqueios.toString())
        val racao = p.linhas.single { it.linha == 0 }
        assertEquals(0, BigDecimal(60).compareTo(racao.disponivel))
        assertEquals(0, BigDecimal(50).compareTo(racao.precoUnitario))
        assertEquals(0, BigDecimal(10).compareTo(p.linhas.single { it.linha == 1 }.disponivel))
    }

    @Test
    fun `previa bloqueia pagamento conciliado e entrega apropriada`() {
        whenever(recons.contrapartidasReconciliacao(270040, 13)).doReturn(listOf(30, 24))
        whenever(estorno.apropriacoes(listOf(270040))).doReturn(listOf(nota()))
        val p = service.previa(658, 270040, admin)
        assertTrue(p.bloqueios.any { it.contains("24") })
        assertTrue(p.bloqueios.any { it.contains("apropriado") })
    }

    @Test
    fun `previa recusa outra filial e outro contrato`() {
        assertThrows<IllegalArgumentException> { service.previa(658, 270040, outraFilial) }
        assertThrows<IllegalArgumentException> { service.previa(659, 270040, admin) }
    }

    // ---------- execucao ----------

    private fun salvaDevolucao(): org.mockito.kotlin.KArgumentCaptor<CreditNotes> {
        val captor = argumentCaptor<CreditNotes>()
        val gravada = Invoice("C1", null, listOf(), "2").also { it.docEntry = 351225; it.docNum = "4410"; it.U_venda_futura = 658 }
        whenever(creditNotes.save(captor.capture())).doReturn(odata(gravada))
        whenever(creditNotes.getById(351225)).doReturn(odata(gravada))
        whenever(recons.reconciliacaoEntre(351225, 14, 270040, 13)).doReturn(listOf(RecomNum(901)))
        whenever(estorno.estornar(any(), eq(listOf(270040)))).doReturn(JournalEntry(listOf(), "vfdv").also { it.JdtNum = 1549985 })
        return captor
    }

    private val pedido = PedidoDevolucaoEntrega("chave-0001", listOf(LinhaPedidoDevolucao(0, BigDecimal(25))))

    @Test
    fun `emite a devolucao copiada da nota e concilia nota mais VFDV x VFET`() {
        val enviado = salvaDevolucao()

        val docs = service.executar(658, 270040, pedido, "devolucao-entrega:270040:chave-0001", papelFilial2)

        val ordem = inOrder(invoices, recons, creditNotes, estorno, conciliacao)
        ordem.verify(invoices).update(eq("{ \"U_conciliar_automatico\" : \"0\", \"U_vf_estornada\" : \"1\"}"), eq("270040"))
        ordem.verify(recons).serviceCancel(any())
        ordem.verify(creditNotes).save(any())
        ordem.verify(estorno).estornar(any(), eq(listOf(270040)))
        ordem.verify(conciliacao).conciliar(270040, 1525641)

        val orin = enviado.firstValue as DevolucaoEntregaPayload
        assertEquals("devolucao-entrega:270040:chave-0001", orin.U_operacao_portal)
        assertEquals("0", orin.U_conciliar_automatico)
        assertEquals(658, orin.U_venda_futura)
        val linha = orin.DocumentLines.single()
        assertEquals(13, linha.BaseType)
        assertEquals(270040, linha.BaseEntry)
        assertEquals(0, linha.BaseLine)
        assertEquals("25", linha.Quantity)
        assertEquals(listOf("DEVOLUCAO", "VFDV"), docs.map { it.tipo })
    }

    @Test
    fun `devolucao emitida vai para o historico com a ORIN`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        salvaDevolucao()
        val docs = service.executar(658, 270040, pedido, "devolucao-entrega:270040:chave-0001", papelFilial2)
        val linha = historico.linhas().single()
        assertEquals("ENTREGA_DEVOLVIDA", linha.U_Tipo)
        assertEquals(658, linha.U_Contrato)
        assertEquals("ORIN", linha.U_DocTipo)
        assertEquals(docs.first().docEntry, linha.U_DocEntry)
    }

    @Test
    fun `devolucao que o SAP nao conciliou com a nota e conciliada pelos saldos em aberto`() {
        salvaDevolucao()
        whenever(recons.reconciliacaoEntre(351225, 14, 270040, 13)).doReturn(listOf())

        service.executar(658, 270040, pedido, "devolucao-entrega:270040:chave-0001", papelFilial2)

        verify(conciliacao).conciliarNotaDevolucao(270040, 351225)
        verify(recons, never()).save(any())
    }

    @Test
    fun `nova tentativa acha a devolucao da operacao e nao emite outra`() {
        salvaDevolucao()
        val gravada = Invoice("C1", null, listOf(), "2").also { it.docEntry = 351225; it.docNum = "4410"; it.U_venda_futura = 658 }
        whenever(creditNotes.get(any<Filter>())).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(gravada)))))

        service.executar(658, 270040, pedido, "devolucao-entrega:270040:chave-0001", papelFilial2)

        verify(creditNotes, never()).save(any())
        verify(recons, never()).serviceCancel(any())
        verify(conciliacao).conciliar(270040, 1525641)
    }

    @Test
    fun `SAP recusa a devolucao - refaz a conciliacao e as marcas da nota`() {
        whenever(creditNotes.save(any())).thenThrow(HttpClientErrorException(HttpStatus.BAD_REQUEST, "recusada"))

        val e = assertThrows<IllegalStateException> {
            service.executar(658, 270040, pedido, "devolucao-entrega:270040:chave-0001", papelFilial2)
        }
        assertTrue(e.message!!.contains("estado anterior"))
        verify(conciliacao).conciliar(270040, 1525641)
        verify(invoices).update(eq("{ \"U_conciliar_automatico\" : \"1\", \"U_vf_estornada\" : \"0\"}"), eq("270040"))
        verify(estorno, never()).estornar(any(), any())
    }

    @Test
    fun `falha antes do POST da devolucao - cancelamento ou erro fora do SAP - devolve a nota ao estado anterior`() {
        whenever(recons.serviceCancel(any())).thenThrow(RuntimeException("conexao caiu"))

        val e = assertThrows<IllegalStateException> {
            service.executar(658, 270040, pedido, "devolucao-entrega:270040:chave-0001", papelFilial2)
        }
        assertTrue(e.message!!.contains("estado anterior"), e.message)
        verify(creditNotes, never()).save(any())
        verify(conciliacao).conciliar(270040, 1525641)
        verify(invoices).update(eq("{ \"U_conciliar_automatico\" : \"1\", \"U_vf_estornada\" : \"0\"}"), eq("270040"))
    }

    @Test
    fun `trava perdida no verificar antes do POST tambem restaura`() {
        val travaPerdida = mock<TravaContratoVendaFutura>()
        whenever(travaPerdida.executar<List<br.andrew.sap.services.comercial.operacao.DocumentoGerado>>(any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.getArgument<Any>(1) as (() -> Unit) -> List<br.andrew.sap.services.comercial.operacao.DocumentoGerado>)
                .invoke { throw br.andrew.sap.services.comercial.ContratoOcupadoException("A trava do contrato foi perdida") }
        }
        val comTrava = DevolucaoEntregaVendaFuturaService(invoices, creditNotes, recons, estorno, conciliacao, travaPerdida, odbc)

        assertThrows<IllegalStateException> { comTrava.executar(658, 270040, pedido, "op", papelFilial2) }
        verify(creditNotes, never()).save(any())
        verify(conciliacao).conciliar(270040, 1525641)
    }

    @Test
    fun `POST sem resposta (timeout) nao restaura - a ORIN pode ter entrado`() {
        whenever(creditNotes.save(any())).thenThrow(org.springframework.web.client.ResourceAccessException("read timeout"))

        assertThrows<org.springframework.web.client.ResourceAccessException> {
            service.executar(658, 270040, pedido, "devolucao-entrega:270040:chave-0001", papelFilial2)
        }
        verify(conciliacao, never()).conciliar(any(), any())
        verify(invoices, never()).update(eq("{ \"U_conciliar_automatico\" : \"1\", \"U_vf_estornada\" : \"0\"}"), any())
    }

    @Test
    fun `POST sem resposta que nao gravou a ORIN - nova tentativa da mesma operacao emite e concilia a nota`() {
        val operacao = "devolucao-entrega:270040:chave-0001"
        whenever(creditNotes.save(any())).thenThrow(org.springframework.web.client.ResourceAccessException("connect timeout"))
        assertThrows<org.springframework.web.client.ResourceAccessException> {
            service.executar(658, 270040, pedido, operacao, papelFilial2)
        }

        // depois do timeout: nota reaberta (marcada, sem conciliacao com o VFET) e nenhuma ORIN da operacao
        whenever(invoices.getById(270040)).doReturn(odata(nota().also { it.U_vf_estornada = 1 }))
        whenever(recons.reconciliacaoEntre(270040, 13, 1525641, 30)).doReturn(listOf())
        whenever(conciliacao.partidas(270040, 1525641)).doReturn(listOf(
            PartidaAberta("NF", 270040, 777, 0, "C1", BigDecimal("5200.00"), BigDecimal.ZERO),
            PartidaAberta("VFET", 1525641, 1525641, 1, "C1", BigDecimal.ZERO, BigDecimal("5200.00"))))
        org.mockito.Mockito.reset(creditNotes)
        whenever(creditNotes.get(any<Filter>())).doReturn(OData(linkedMapOf("value" to listOf<Any>())))
        val enviado = salvaDevolucao()

        val docs = service.executar(658, 270040, pedido, operacao, papelFilial2)

        assertEquals(operacao, (enviado.firstValue as DevolucaoEntregaPayload).U_operacao_portal)
        assertEquals(listOf("DEVOLUCAO", "VFDV"), docs.map { it.tipo })
        verify(estorno).estornar(any(), eq(listOf(270040)))
        verify(conciliacao).conciliar(270040, 1525641)
        // a previa da tela continua bloqueando esse estado para outra devolucao
        assertTrue(service.previa(658, 270040, papelFilial2).bloqueios.any { it.contains("recuperacao pendente") })
    }

    @Test
    fun `previa bloqueia nova devolucao com devolucao do portal sem VFDV ou nota reaberta sem conciliacao`() {
        whenever(conciliacao.devolucoesSemEstorno(270040)).doReturn(listOf(DevolucaoPendente(351225, "4410", "devolucao-entrega:270040:k1")))
        val pendente = service.previa(658, 270040, papelFilial2)
        assertTrue(pendente.bloqueios.any { it.contains("4410") && it.contains("mesma confirmacao") }, pendente.bloqueios.toString())

        whenever(conciliacao.devolucoesSemEstorno(270040)).doReturn(listOf())
        whenever(conciliacao.partidas(270040, 1525641)).doReturn(listOf(
            PartidaAberta("NF", 270040, 777, 0, "C1", BigDecimal("5200.00"), BigDecimal.ZERO)))
        val reaberta = service.previa(658, 270040, papelFilial2)
        assertTrue(reaberta.bloqueios.any { it.contains("recuperacao pendente") }, reaberta.bloqueios.toString())

        whenever(conciliacao.partidas(270040, 1525641)).thenThrow(RuntimeException("odbc"))
        assertTrue(service.previa(658, 270040, papelFilial2).bloqueios.any { it.contains("devolucao pendente") })
    }

    @Test
    fun `quantidade acima do disponivel nao grava nada`() {
        assertThrows<IllegalArgumentException> {
            service.executar(658, 270040, PedidoDevolucaoEntrega("chave-0002", listOf(LinhaPedidoDevolucao(0, BigDecimal(61)))),
                "op", papelFilial2)
        }
        verify(invoices, never()).update(any<String>(), any())
        verify(creditNotes, never()).save(any())
    }

    @Test
    fun `bloqueio da previa impede a emissao`() {
        whenever(recons.contrapartidasReconciliacao(270040, 13)).doReturn(listOf(24))
        assertThrows<IllegalStateException> { service.executar(658, 270040, pedido, "op", papelFilial2) }
        verify(creditNotes, never()).save(any())
    }

    @Test
    fun `lote unico vai com a quantidade devolvida, varios lotes parcial vai para o SAP`() {
        val previa = service.previa(658, 270040, admin)
        val umLote = service.linhasDaDevolucao(nota(listOf(BatchStock("L1", "100"))), previa, pedido)
        assertEquals("25", umLote.single().BatchNumbers.single().Quantity)
        assertEquals("L1", umLote.single().BatchNumbers.single().BatchNumber)
        assertThrows<IllegalArgumentException> {
            service.linhasDaDevolucao(nota(listOf(BatchStock("L1", "50"), BatchStock("L2", "50"))), previa, pedido)
        }
    }

    @Test
    fun `assinatura do pedido ignora ordem e linhas zeradas`() {
        val a = PedidoDevolucaoEntrega("k", listOf(LinhaPedidoDevolucao(1, BigDecimal("2.0")), LinhaPedidoDevolucao(0, BigDecimal(5)), LinhaPedidoDevolucao(3, BigDecimal.ZERO)))
        val b = PedidoDevolucaoEntrega("k", listOf(LinhaPedidoDevolucao(0, BigDecimal(5)), LinhaPedidoDevolucao(1, BigDecimal(2))))
        assertEquals(a.assinatura(), b.assinatura())
    }
}
