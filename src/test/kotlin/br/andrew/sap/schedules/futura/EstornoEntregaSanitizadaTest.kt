package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.devolucao.Reclassificacao
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.ResultadoRedutora
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Devolucao lancada no SAP de uma entrega sem apropriacao: o VFDV vai contra o VFET. Se a sanitizacao ja
 * estornou o VFET (ou a entrega nunca foi reclassificada), o estorno() nao lanca nada e a ORIN fica com a
 * marca para nova tentativa.
 */
class EstornoEntregaSanitizadaTest {
    private val creditNotes = mock<CreditNotesService>()
    private val invoices = mock<InvoiceService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val apropriacao = mock<ApropriacaoDevolucaoService>()
    private val schedule = ReclassificacaoEntregaVendaFuturaSchedule(
        mock(), mock(), mock(), mock(), creditNotes, mock(), invoices, mock(), estorno, mock(), mock(),
        listOf(11), "FIN0000002", 79, "2.1.2.001.00004"
    ).also { it.trava = travaLocal(); it.conciliacaoDevolucao = conciliacao; it.apropriacaoDevolucao = apropriacao }

    private fun odata(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(v)))

    init {
        val devolucao = Invoice("C1", null, listOf(Product("PAC0000099", "3", "0").also {
            it.BaseType = 13; it.BaseEntry = 273730; it.BaseLine = 0
        }), "11").also { it.docEntry = 326673; it.docNum = "3177"; it.U_venda_futura = 627 }
        val pagina = odata(listOf(devolucao))
        whenever(creditNotes.get(any<Filter>())).doReturn(pagina)
        whenever(creditNotes.getAllNextBy(any(), eq(Invoice::class.java))).doAnswer { pagina.tryGetValues(Invoice::class.java) }
        whenever(estorno.baseInvoiceEntriesFromDevolucao(any())).doReturn(listOf(273730))
        whenever(conciliacao.reclassificacaoComLegado(any())).doReturn(Reclassificacao(42, "VFET"))
        whenever(apropriacao.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doReturn(ResultadoRedutora())
        whenever(invoices.getById(273730)).doReturn(odata(Invoice("C1", null, listOf(), "11").also { it.docEntry = 273730; it.docNum = "3808" }))
    }

    @Test fun `entrega sanitizada nao recebe VFDV`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenThrow(IllegalStateException("não tem reclassificação (VFET) ativa"))
        schedule.estorno()
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test fun `falha da conciliacao mantem a devolucao pendente`() {
        whenever(conciliacao.reclassificacaoComLegado(any())).thenReturn(Reclassificacao(42, "VFET"))
        whenever(conciliacao.conciliar(273730, 42)).thenThrow(IllegalStateException("saldo divergente"))
        schedule.estorno()
        verify(estorno).estornar(any(), eq(listOf(273730)), any())
        verify(invoices, never()).update(any<String>(), any<String>())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test fun `entrega com VFET ativo segue no estorno`() {
        schedule.estorno()
        verify(estorno).estornar(any(), eq(listOf(273730)), any())
        verify(apropriacao).fecharRedutora(any(), eq(42), eq("SAP-ORIN-326673"), eq(emptyList()), eq("3177"), any(), any())
        verify(creditNotes).update(eq("{ \"U_conciliar_automatico\" : \"0\"}"), eq("326673"))
    }

    @Test fun `retry reutiliza a apropriacao de saldo sem estornar como apropriacao original`() {
        val saldo = Invoice("C1", null, listOf(), "11").also {
            it.docEntry = 500; it.docNum = "500"; it.U_operacao_portal = "SAP-ORIN-326673"
        }
        whenever(estorno.apropriacoes(eq(listOf(273730)))).thenReturn(listOf(saldo))
        whenever(conciliacao.reclassificacaoComLegado(any())).thenReturn(Reclassificacao(42, "VFEC"))

        schedule.estorno()

        verify(estorno).estornar(any(), eq(listOf(273730)), eq(true))
        verify(conciliacao, never()).conciliar(any(), any())
        verify(apropriacao).fecharRedutora(any(), eq(42), eq("SAP-ORIN-326673"), eq(emptyList()), eq("3177"), any(), any())
    }
}

/** Segunda devolucao parcial no SAP: a apropriacao ativa e a do saldo da primeira, nao a original. */
class SegundaDevolucaoManualTest {
    private val creditNotes = mock<CreditNotesService>()
    private val invoices = mock<InvoiceService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val apropriacao = mock<ApropriacaoDevolucaoService>()
    private val desfaz = mock<br.andrew.sap.services.comercial.devolucao.v2.DesfazSaldoReapropriadoService>()
    private val schedule = ReclassificacaoEntregaVendaFuturaSchedule(
        mock(), mock(), mock(), mock(), creditNotes, mock(), invoices, mock(), estorno, mock(), mock(),
        listOf(11), "FIN0000002", 79, "2.1.2.001.00004"
    ).also { it.trava = travaLocal(); it.conciliacaoDevolucao = conciliacao; it.apropriacaoDevolucao = apropriacao; it.desfazSaldo = desfaz }

    private fun odata(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(v)))
    private val ativas = mutableListOf<Invoice>()
    private val passos = mutableListOf<String>()

    private fun apropriada(operacao: String?) = Invoice("C1", null, listOf(), "11").also { it.docEntry = 500; it.docNum = "500"; it.U_operacao_portal = operacao }

    private fun processar(orin: Int) {
        val devolucao = Invoice("C1", null, listOf(Product("PAC0000099", "1", "0").also { it.BaseType = 13; it.BaseEntry = 273730; it.BaseLine = 0 }), "11")
            .also { it.docEntry = orin; it.docNum = "$orin"; it.U_venda_futura = 627 }
        val pagina = odata(listOf(devolucao))
        whenever(creditNotes.get(any<Filter>())).doReturn(pagina)
        whenever(creditNotes.getAllNextBy(any(), eq(Invoice::class.java))).doAnswer { pagina.tryGetValues(Invoice::class.java) }
        schedule.estorno()
    }

    init {
        whenever(estorno.baseInvoiceEntriesFromDevolucao(any())).doReturn(listOf(273730))
        whenever(estorno.apropriacoes(any())).doAnswer { ativas.toList() }
        whenever(estorno.estornar(any(), any(), any())).doAnswer {
            passos += "VFDV ${it.getArgument<Invoice>(0).docEntry} sem=${it.getArgument<Boolean>(2)}"; mock()
        }
        whenever(conciliacao.reclassificacaoComLegado(any())).doAnswer { Reclassificacao(42, if (ativas.isEmpty()) "VFET" else "VFEC") }
        whenever(desfaz.desfazer(any(), any(), any())).doAnswer { passos += "desfaz"; ativas.clear(); listOf(10, 11) }
        whenever(apropriacao.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doAnswer {
            passos += "saldo ${it.getArgument<String>(2)} ${it.getArgument<List<Int>>(3)}"
            ativas.clear(); ativas += apropriada(it.getArgument(2)); ResultadoRedutora()
        }
        whenever(invoices.getById(273730)).doReturn(odata(Invoice("C1", null, listOf(), "11").also { it.docEntry = 273730; it.docNum = "3808" }))
    }

    @Test fun `duas devolucoes manuais seguidas refazem so o saldo`() {
        processar(1)
        processar(2)
        org.junit.jupiter.api.Assertions.assertEquals(listOf(
            "VFDV 1 sem=true", "saldo SAP-ORIN-1 []",
            "desfaz", "VFDV 2 sem=true", "saldo SAP-ORIN-2 [10, 11]"), passos)
    }

    @Test fun `devolucao manual depois de uma do portal tambem desfaz o saldo`() {
        ativas += apropriada("devolucao-entrega:273730:chave")
        processar(2)
        org.junit.jupiter.api.Assertions.assertEquals(listOf("desfaz", "VFDV 2 sem=true", "saldo SAP-ORIN-2 [10, 11]"), passos)
    }

    @Test fun `apropriacao original segue no caminho antigo`() {
        ativas += apropriada(null)
        processar(1)
        org.junit.jupiter.api.Assertions.assertEquals(listOf("VFDV 1 sem=false"), passos)
    }

    @Test fun `falha ao desfazer nao lanca VFDV e a devolucao continua pendente`() {
        ativas += apropriada("SAP-ORIN-1")
        whenever(desfaz.desfazer(any(), any(), any())).thenThrow(IllegalStateException("periodo fechado"))
        processar(2)
        org.junit.jupiter.api.Assertions.assertEquals(listOf<String>(), passos)
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }
}

/** Duas instancias: a ORIN ja tratada pela outra (marca zerada) nao e estornada de novo; contrato ocupado espera. */
class EstornoSobTravaTest {
    private val creditNotes = mock<CreditNotesService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val trava = mock<br.andrew.sap.services.comercial.TravaContratoVendaFutura>()
    private val invoices = mock<InvoiceService>()
    private val apropriacao = mock<ApropriacaoDevolucaoService>()
    private val schedule = ReclassificacaoEntregaVendaFuturaSchedule(
        mock(), mock(), mock(), mock(), creditNotes, mock(), invoices, mock(), estorno, mock(), mock(),
        listOf(11), "FIN0000002", 79, "2.1.2.001.00004"
    ).also { it.trava = trava; it.apropriacaoDevolucao = apropriacao; it.conciliacaoDevolucao = mock<ConciliacaoDevolucaoEntregaService>().also { c ->
        whenever(c.reclassificacaoComLegado(any())).thenReturn(Reclassificacao(42, "VFET"))
    } }

    private fun odata(v: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(v)))
    private val devolucao = Invoice("C1", null, listOf(Product("PAC0000099", "3", "0").also {
        it.BaseType = 13; it.BaseEntry = 273730; it.BaseLine = 0
    }), "11").also { it.docEntry = 326673; it.docNum = "3177"; it.U_venda_futura = 627 }

    init {
        val pagina = odata(listOf(devolucao))
        whenever(creditNotes.getAllNextBy(any(), eq(Invoice::class.java))).doAnswer { pagina.tryGetValues(Invoice::class.java) }
        whenever(estorno.baseInvoiceEntriesFromDevolucao(any())).doReturn(listOf(273730))
        whenever(invoices.getById(273730)).doReturn(odata(Invoice("C1", null, listOf(), "11").also { it.docEntry = 273730; it.docNum = "3808" }))
        whenever(apropriacao.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doReturn(ResultadoRedutora())
    }

    @Test fun `ja tratada por outra instancia nao estorna`() {
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(devolucao)), odata(listOf<Invoice>()))
        whenever(trava.executar<Unit>(eq(627), any())).doAnswer { it.getArgument<(() -> Unit) -> Unit>(1).invoke { } }
        schedule.estorno()
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test fun `contrato ocupado fica para a proxima execucao`() {
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(devolucao)))
        whenever(trava.executar<Unit>(eq(627), any())).thenThrow(br.andrew.sap.services.comercial.ContratoOcupadoException("ocupado"))
        schedule.estorno()
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test fun `estorno marca a entrega como devolvida antes de zerar a ORIN`() {
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(devolucao)))
        whenever(trava.executar<Unit>(eq(627), any())).doAnswer { it.getArgument<(() -> Unit) -> Unit>(1).invoke { } }
        schedule.estorno()
        val ordem = org.mockito.Mockito.inOrder(estorno, invoices, creditNotes)
        ordem.verify(estorno).estornar(any(), eq(listOf(273730)), any())
        ordem.verify(invoices).update(eq("{ \"U_vf_estornada\" : \"1\"}"), eq("273730"))
        ordem.verify(creditNotes).update(eq("{ \"U_conciliar_automatico\" : \"0\"}"), eq("326673"))
    }

    @Test fun `saldo apos devolucao e apropriado dentro da trava antes de limpar a ORIN`() {
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(devolucao)), odata(listOf(devolucao)))
        whenever(trava.executar<Unit>(eq(627), any())).doAnswer { it.getArgument<(() -> Unit) -> Unit>(1).invoke { } }

        schedule.estorno()

        val ordem = org.mockito.Mockito.inOrder(trava, apropriacao, invoices, creditNotes)
        ordem.verify(trava).executar<Unit>(eq(627), any())
        ordem.verify(apropriacao).fecharRedutora(any(), eq(42), eq("SAP-ORIN-326673"), eq(emptyList()), eq("3177"), any(), any())
        ordem.verify(invoices).update(eq("{ \"U_vf_estornada\" : \"1\"}"), eq("273730"))
        ordem.verify(creditNotes).update(eq("{ \"U_conciliar_automatico\" : \"0\"}"), eq("326673"))
    }
}
