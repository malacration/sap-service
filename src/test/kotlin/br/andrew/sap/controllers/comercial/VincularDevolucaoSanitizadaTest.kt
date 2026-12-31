package br.andrew.sap.controllers.comercial

import JournalEntry
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.base.Service
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.VincularDevolucao
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.PedidoRecusadoException
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.devolucao.Reclassificacao
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired

/**
 * A sanitizacao estorna o VFET e o VFEC da entrega juntos. Vincular depois uma devolucao avulsa a essa
 * nota nao pode escolher o lancamento estornado e postar um VFDV contra a redutora do cliente: para
 * antes de qualquer gravacao.
 */
class VincularDevolucaoSanitizadaTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val invoices = mock<InvoiceService>()
    private val creditNotes = mock<CreditNotesService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val journal = mock<JournalEntriesService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val trava = travaLocal()
    private val lista = mock<br.andrew.sap.services.comercial.ListaCorrecaoPendencias>()
    private val controller = ContratoVendaFuturaController(contratos, mock(), invoices, creditNotes, mock(), mock(),
        mock(), mock(), mock(), estorno, journal, mock(), 9, mock(), mock(), mock(), mock()).also { it.conciliacaoDevolucaoEntrega = conciliacao; it.travaContrato = trava; it.listaCorrecao = lista }

    private fun odata(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(v)))
    private fun odataLista(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(v))))

    init {
        val contrato = Contrato(1, "C1", mutableListOf(Item("A", "Produto A", 1.0, 1.0, 1.0, 0.0, 0.0, "SC")), 45, "X", 2).also { it.DocEntry = 700 }
        val nota = Invoice("C1", null, listOf(Product("A", "3", "10").apply { LineNum = 0 }), "2").also {
            it.docEntry = 500; it.docNum = "3808"; it.U_venda_futura = 700; it.DocTotal = "30.00"; it.TransNum = 5000
        }
        val devolucao = Invoice("C1", null, listOf(Product("A", "3", "10").apply { BaseType = 13; BaseEntry = 500; BaseLine = 0 }), "2").also {
            it.docEntry = 900; it.docNum = "77"; it.DocTotal = "30.00"; it.TransNum = 9000
        }
        whenever(contratos.getById(700)).thenReturn(odata(contrato))
        whenever(creditNotes.get(any<Filter>())).thenReturn(odataLista(devolucao))
        devolucaoCompleta(devolucao.DocumentLines)
        whenever(invoices.getById(500)).thenReturn(odata(nota))
    }

    private fun produto(base: Int? = null, tipo: Int = 13, quantidade: String = "3") = Product("A", quantidade, "10").apply {
        BaseType = if (base == null) -1 else tipo
        BaseEntry = base
    }

    private fun referencia(nota: Int?, tipo: Any = "rot_SalesInvoice") = mapOf("RefObjType" to tipo, "RefDocEntr" to nota)

    private fun devolucaoCompleta(linhas: List<DocumentLines>, referencias: Any? = emptyList<Any>()) {
        val dados = mutableMapOf("CardCode" to "C1", "DocEntry" to 900, "DocNum" to "77", "DocTotal" to "30.00",
            "TransNum" to 9000, "BPL_IDAssignedToInvoice" to "2", "DocumentLines" to linhas)
        referencias?.let { dados["DocumentReferences"] = it }
        whenever(creditNotes.getById(900)).thenReturn(odata(dados))
    }

    @Test fun `nota sanitizada sem reclassificacao ativa para antes de gravar`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenThrow(IllegalStateException("não tem reclassificação (VFET) ativa"))
        val erro = assertThrows<Exception> { controller.vincularDevolucao(700, VincularDevolucao(77, 500)) }
        assertTrue("única reclassificação (VFET) ativa" in erro.message!!, erro.message)
        verify(creditNotes, never()).update(any<String>(), any<String>())
        verify(estorno, never()).estornar(any(), any(), any())
        verifyNoInteractions(journal)
    }

    @Test fun `VFEC ativo sem apropriacao ativa tambem para`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenReturn(Reclassificacao(42, "VFEC"))
        val erro = assertThrows<Exception> { controller.vincularDevolucao(700, VincularDevolucao(77, 500)) }
        assertTrue("VFEC ativa" in erro.message!!, erro.message)
        verify(creditNotes, never()).update(any<String>(), any<String>())
        verify(estorno, never()).estornar(any(), any(), any())
    }

    private fun prontaParaVincular() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenReturn(Reclassificacao(42, "VFET"))
        whenever(journal.getAll(eq(JournalEntry::class.java), any<Filter>())).thenReturn(listOf(JournalEntry(listOf(), "vfet").also { it.JdtNum = 42 }))
        whenever(estorno.estornar(any(), any(), any())).thenReturn(JournalEntry(listOf(), "vfdv").also { it.JdtNum = 99 })
        controller.historico = mock()
        controller.statusContrato = mock()
    }

    @Test fun `vinculo concilia o estorno nas contas do cliente antes de marcar a nota`() {
        prontaParaVincular()
        controller.vincularDevolucao(700, VincularDevolucao(77, 500))
        inOrder(conciliacao, invoices) {
            verify(conciliacao).conciliarEstorno(500, 42, 99)
            verify(invoices).update(eq("{\"U_vf_estornada\": \"1\"}"), eq("500"))
        }
    }

    @Test fun `falha ao conciliar o estorno deixa a nota sem marca, para tentar de novo`() {
        prontaParaVincular()
        whenever(conciliacao.conciliarEstorno(any(), any(), any())).thenThrow(IllegalStateException("análise manual"))
        assertThrows<IllegalStateException> { controller.vincularDevolucao(700, VincularDevolucao(77, 500)) }
        verify(invoices, never()).update(any<String>(), any<String>())
        verify(creditNotes, never()).update(eq("{\"U_conciliar_automatico\": \"0\"}"), any<String>())
    }

    @Test fun `trava perdida no meio para antes da proxima gravacao`() {
        prontaParaVincular()
        val perdida = mock<br.andrew.sap.services.comercial.TravaContratoVendaFutura>()
        var conferencias = 0
        whenever(perdida.executar(eq(700), any<(() -> Unit) -> Any>())).thenAnswer {
            it.getArgument<(() -> Unit) -> Any>(1).invoke { if (++conferencias > 1) throw br.andrew.sap.services.comercial.ContratoOcupadoException("perdida") }
        }
        controller.travaContrato = perdida
        val r = vincularPelaRota()
        assertEquals(503, r.status)
        val corpo = r.getContentAsString(Charsets.UTF_8)
        assertTrue("Tente novamente para terminar" in corpo && "\"codigo\":\"RESULTADO_INCERTO\"" in corpo, corpo)
        verify(creditNotes).update(eq("{\"U_venda_futura\": 700}"), eq("900"))
        verify(estorno, never()).estornar(any(), any(), any())
        verify(invoices, never()).update(any<String>(), any<String>())
    }

    @Test fun `numero repetido - vale a devolucao do cliente do contrato, e duas dele param`() {
        prontaParaVincular()
        fun devolucao(entry: Int, cliente: String) = Invoice(cliente, null, listOf(), "2").also { it.docEntry = entry; it.docNum = "77" }
        fun achadas(vararg d: Invoice) = whenever(creditNotes.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(d.toList()))))
        achadas(devolucao(899, "C2"), devolucao(900, "C1"), devolucao(901, "C1"))
        conferirRecusa(409, "O cliente tem mais de uma devolução com o número 77")
        achadas(devolucao(899, "C2"), devolucao(900, "C1"))
        controller.vincularDevolucao(700, VincularDevolucao(77, 500))
        verify(creditNotes, never()).getById(899)
    }

    private fun vincularPelaRota(devolucao: Int = 77) = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(VendaFuturaStatusHandler())
        .setMessageConverters(br.andrew.sap.infrastructure.json.JacksonMappers.springHttpConverter()).build()
        .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/contrato-venda-futura/700/vincular-devolucao")
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("""{"devolucaoDocNum":$devolucao,"notaSaidaDocEntry":500}"""))
        .andReturn().response

    private fun conferirRecusa(status: Int, mensagem: String, devolucao: Int = 77) {
        val r = vincularPelaRota(devolucao)
        val corpo = r.getContentAsString(Charsets.UTF_8)
        assertEquals(status, r.status, corpo)
        assertTrue("\"mensagem\":\"$mensagem" in corpo, corpo)
        verify(creditNotes, never()).update(any<String>(), any<String>())
        verify(invoices, never()).update(any<String>(), any<String>())
        verify(estorno, never()).estornar(any(), any(), any())
    }

    @Test fun `duas notas nas bases sao recusadas antes de gravar`() {
        devolucaoCompleta(listOf(produto(500), produto(501)))
        conferirRecusa(400, "A devolução 77 tem mais de uma nota de saída. Faça uma devolução para cada nota.")
        verifyNoInteractions(controller.internalReconciliationsService, journal)
    }

    @Test fun `base e referencia de notas distintas sao recusadas antes de gravar`() {
        devolucaoCompleta(listOf(produto(500)), listOf(referencia(501)))
        conferirRecusa(400, "A devolução 77 tem mais de uma nota de saída. Faça uma devolução para cada nota.")
    }

    @Test fun `duas notas referenciadas sem base sao recusadas antes de gravar`() {
        devolucaoCompleta(listOf(produto()), listOf(referencia(500), referencia(501)))
        conferirRecusa(400, "A devolução 77 tem mais de uma nota de saída. Faça uma devolução para cada nota.")
    }

    @Test fun `referencia a outra nota na devolucao avulsa e recusada antes de gravar`() {
        devolucaoCompleta(listOf(produto()), listOf(referencia(501)))
        conferirRecusa(400, "A devolução 77 referencia uma nota de saída diferente da selecionada")
    }

    @Test fun `itens com e sem base sao recusados antes de gravar`() {
        devolucaoCompleta(listOf(produto(500), produto()))
        conferirRecusa(400, "A devolução 77 tem itens com e sem documento base")
    }

    @Test fun `mesma nota nas duas linhas e nas referencias aceita linha de texto e outros tipos conhecidos`() {
        prontaParaVincular()
        devolucaoCompleta(listOf(produto(500), produto(500), Service("0", "0")),
            listOf(
                referencia(500), referencia(500, 13), referencia(501, "rot_SalesOrder"), referencia(null, -1),
                referencia(502, "rot_OriginalARDownPayment"), referencia(502, 20301), referencia(502, "20301")
            ))
        controller.vincularDevolucao(700, VincularDevolucao(77, 500))
        verify(creditNotes).update(eq("{\"U_venda_futura\": 700}"), eq("900"))
    }

    @Test fun `devolucao avulsa sem referencias continua vinculavel`() {
        prontaParaVincular()
        devolucaoCompleta(listOf(produto()))
        controller.vincularDevolucao(700, VincularDevolucao(77, 500))
        verify(creditNotes).update(eq("{\"U_venda_futura\": 700}"), eq("900"))
    }

    @Test fun `base de adiantamento nao conta como nota de saida`() {
        prontaParaVincular()
        devolucaoCompleta(listOf(produto(501, tipo = 203)), listOf(referencia(500)))
        controller.vincularDevolucao(700, VincularDevolucao(77, 500))
        verify(creditNotes).update(eq("{\"U_venda_futura\": 700}"), eq("900"))
    }

    @Test fun `resposta sem a colecao de referencias impede o vinculo antes de gravar`() {
        devolucaoCompleta(listOf(produto()), referencias = null)
        conferirRecusa(409, "Não foi possível conferir as referências da devolução 77 no SAP")
    }

    @ParameterizedTest
    @ValueSource(strings = [
        """[{"RefObjType":"unrecognized","RefDocEntr":501}]""",
        """[{"RefObjType":999,"RefDocEntr":501}]""",
        "[null]",
        """{"RefObjType":"rot_SalesOrder","RefDocEntr":501}""",
        """[{"RefObjType":"rot_SalesInvoice","RefDocEntr":{}}]""",
    ])
    fun `referencias invalidas impedem o vinculo antes de gravar`(referencias: String) {
        prontaParaVincular()
        devolucaoCompleta(listOf(produto()), OData().mapper.readTree(referencias))
        conferirRecusa(409, "Não foi possível conferir as referências da devolução 77 no SAP")
    }

    @Test fun `contrato ou devolucao na lista de correcao e 409 sem gravar`() {
        prontaParaVincular()
        whenever(lista.contemDevolucaoSemEsperar(900)).thenReturn(true)
        conferirRecusa(409, "O contrato está em Correção de pendências")
        whenever(lista.contemContratoSemEsperar(700)).thenReturn(true)
        conferirRecusa(409, "O contrato está em Correção de pendências")
    }

    @Test fun `numero de devolucao que nao existe e 400 com a mensagem, sem gravar`() {
        whenever(creditNotes.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to "[]")))
        conferirRecusa(400, "Devolução com DocNum 78 não encontrada", 78)
    }

    @Test fun `situacao que nao permite o vinculo e 409 com a mensagem, sem gravar`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenReturn(Reclassificacao(42, "VFEC"))
        conferirRecusa(409, "A nota de saída 3808 tem reclassificação VFEC ativa")
    }

    @Test fun `recusa depois de comecar a gravar nao vira 4xx`() {
        prontaParaVincular()
        listOf(SituacaoRecusadaException("x"), PedidoRecusadoException("x")).forEach {
            org.mockito.kotlin.doThrow(it).whenever(conciliacao).conciliarEstorno(any(), any(), any())
            assertThrows<jakarta.servlet.ServletException> { vincularPelaRota() }
        }
    }

    @Test
    fun `contrato ocupado nao vincula nem le o SAP`() {
        trava.executar(700) {
            assertThrows<ContratoOcupadoException> { controller.vincularDevolucao(700, VincularDevolucao(77, 500)) }
        }
        verifyNoInteractions(contratos, creditNotes, invoices, estorno, journal)
    }

    @Test
    fun `sem o bean da trava a aplicacao nao sobe`() {
        assertTrue(ContratoVendaFuturaController::class.java.getDeclaredField("travaContrato").getAnnotation(Autowired::class.java).required)
    }
}
