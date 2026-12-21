package br.andrew.sap.services.comercial.devolucao

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.devolucao.v2.AcoesDevolucaoServiceLayer
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoPlano
import br.andrew.sap.services.comercial.devolucao.v2.BaseValoresDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.Bloqueio
import br.andrew.sap.services.comercial.devolucao.v2.DisponibilidadeDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.ExtraPlano
import br.andrew.sap.services.comercial.devolucao.v2.ItensDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.LinhaDisponivelDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.LinhaFiscalDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.LinhaPedidoDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.MarcasNotaDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.MembroRedutora
import br.andrew.sap.services.comercial.devolucao.v2.ParametrosFiscais
import br.andrew.sap.services.comercial.devolucao.v2.ParametrosFiscaisDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.PedidoDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.PlanoApropriacao
import br.andrew.sap.services.comercial.devolucao.v2.PreviaEsperada
import br.andrew.sap.services.comercial.devolucao.v2.ResultadoRedutora
import br.andrew.sap.services.comercial.devolucao.v2.SaquePlano
import br.andrew.sap.services.comercial.devolucao.v2.SelecaoDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.SituacaoApropriacao
import br.andrew.sap.services.comercial.devolucao.v2.ValorLinhaDevolucao
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal

class DevolucaoEntregaVendaFuturaServiceTest {

    private val invoices = mock<InvoiceService>()
    private val creditNotes = mock<CreditNotesService>()
    private val recons = mock<InternalReconciliationsService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val odbc = mock<OdbcClient>()
    private val trava = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>())
    private val disponibilidade = mock<DisponibilidadeDevolucaoEntrega>()
    private val fiscal = mock<ParametrosFiscaisDevolucao>()
    private val apropriacao = mock<ApropriacaoDevolucaoService>()
    private val acoes = mock<AcoesDevolucaoServiceLayer>()
    private val batch = mock<BatchService>()
    private val lancamentos = mock<JournalEntriesService>()
    private val service = DevolucaoEntregaVendaFuturaService(invoices, creditNotes, recons, estorno, conciliacao, trava, odbc,
        disponibilidade, SelecaoDevolucaoEntrega(), fiscal, apropriacao, acoes, batch, lancamentos)

    private val admin = User("1", "Ana", UserOriginEnum.SalePerson, "ana", "", "", listOf(), listOf("admin"))
    private val papelFilial2 = User("2", "Bia", UserOriginEnum.SalePerson, "bia", "", "", listOf(2), listOf("vf_devolucao_entrega"))
    private val outraFilial = User("3", "Caio", UserOriginEnum.SalePerson, "caio", "", "", listOf(4), listOf("vf_devolucao_entrega"))

    private val cancelarConciliacao = mock<EntitiesService<Any>>()
    private val cancelarNota = mock<EntitiesService<Any>>()

    private val operacao = "devolucao-entrega:270040:chave-0001"

    private fun odata(any: Any) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(any)))

    private fun nota() = Invoice("C1", null, listOf(
        Product("RACAO", "100", "50.00", 9).also { it.LineNum = 0; it.LineTotal = 5000.0 },
        Product("SAL", "10", "20.00", 9).also { it.LineNum = 1; it.LineTotal = 200.0 },
    ), "2").also {
        it.docEntry = 270040; it.docNum = "88001"; it.U_venda_futura = 658; it.U_entrega_vf = 1; it.DocTotal = "5200.00"
    }

    private fun itens() = ItensDevolucao(658, 270040, "88001", "v1", listOf(
        LinhaDisponivelDevolucao(0, "RACAO", "Racao", "SC", false, BigDecimal(100), BigDecimal(40), BigDecimal(60), BigDecimal(50), listOf()),
        LinhaDisponivelDevolucao(1, "SAL", "Sal", "SC", false, BigDecimal(10), BigDecimal.ZERO, BigDecimal(10), BigDecimal(20), listOf()),
    ), listOf(), BaseValoresDevolucao(2, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, listOf(
        ValorLinhaDevolucao(0, BigDecimal("5000.00"), BigDecimal.ZERO, BigDecimal.ZERO),
        ValorLinhaDevolucao(1, BigDecimal("200.00"), BigDecimal.ZERO, BigDecimal.ZERO),
    )))

    private val vazio = PlanoApropriacao(SituacaoApropriacao.NAO_APROPRIADA, 1525641, "VFET", null, listOf(), null, listOf(),
        listOf(), listOf(), "2026-12-18", listOf())

    private fun apropriado(saque: String = "5200.00", extras: List<ExtraPlano> = listOf()) =
        PlanoApropriacao(SituacaoApropriacao.APROPRIADA, 1525641, "VFEC",
            ApropriacaoPlano(275000, "9001", "2026-11-10", 1537000, BigDecimal("5200.00"), null),
            listOf(SaquePlano(275000, 10807, "501", BigDecimal(saque))), 511000,
            listOf(MembroRedutora(1525641, 1, "VFET", BigDecimal("5200.00"), false),
                MembroRedutora(1537000, 0, "APROPRIACAO", BigDecimal("5200.00"), true)),
            extras, listOf(), "2026-12-18", listOf())

    private val pronto = ParametrosFiscais("PRONTO", linhas = listOf(LinhaFiscalDevolucao(0, 9, "1202")))

    private fun pedido(previa: String? = null) = PedidoDevolucaoEntrega("chave-0001",
        listOf(LinhaPedidoDevolucao(0, "RACAO", BigDecimal(10), listOf())),
        previa?.let { PreviaEsperada(it, BigDecimal("500.00"), BigDecimal.ZERO) })

    @BeforeEach
    fun base() {
        whenever(invoices.getById(270040)).doReturn(odata(nota()))
        whenever(disponibilidade.consultar(eq(658), eq(270040), any())).doReturn(itens())
        whenever(disponibilidade.casasQuantidade()).doReturn(2)
        whenever(conciliacao.reclassificacao(any())).doReturn(Reclassificacao(1525641, "VFET"))
        whenever(conciliacao.devolucoesSemEstorno(270040)).doReturn(listOf())
        whenever(conciliacao.partidas(270040, 1525641)).doReturn(listOf())
        whenever(apropriacao.planejar(270040, 1525641, "VFET")).doReturn(vazio)
        whenever(recons.contrapartidasReconciliacao(270040, 13)).doReturn(listOf(30))
        whenever(recons.reconciliacaoEntre(270040, 13, 1525641, 30)).doReturn(listOf(RecomNum(900)))
        whenever(fiscal.resolver(any(), any())).doReturn(pronto)
        whenever(odbc.consultar(any(), any(), any())).doReturn(QueryResponse(rows = listOf(mapOf("Livre" to "0", "Adiantamentos" to 1))))
        whenever(creditNotes.get(any<Filter>())).doReturn(OData(linkedMapOf("value" to listOf<Any>())))
        whenever(acoes.cancelarConciliacao).doReturn(cancelarConciliacao)
        whenever(acoes.cancelarNotaComData).doReturn(cancelarNota)
    }

    // ---------- previa ----------

    @Test
    fun `previa GET mostra as linhas da disponibilidade, sem selecao e sem bloqueio`() {
        val p = service.previa(658, 270040, papelFilial2)
        assertTrue(p.bloqueios.isEmpty(), p.bloqueios.toString())
        assertEquals(null, p.selecao)
        assertEquals(0, BigDecimal(60).compareTo(p.linhas.single { it.linha == 0 }.disponivel))
        assertEquals("NAO_APROPRIADA", p.apropriacao.situacao)
        assertEquals(32, p.assinatura.length)
    }

    @Test
    fun `previa POST da nota apropriada mostra o que sera desfeito, o liberado e o saldo reapropriado`() {
        whenever(conciliacao.reclassificacao(any())).doReturn(Reclassificacao(1525641, "VFEC"))
        whenever(apropriacao.planejar(270040, 1525641, "VFEC")).doReturn(apropriado())
        val p = service.previa(658, 270040, admin, pedido())
        assertTrue(p.bloqueios.isEmpty(), p.bloqueios.toString())
        assertEquals("APROPRIADA", p.apropriacao.situacao)
        assertEquals(275000, p.apropriacao.documento!!.docEntry)
        assertEquals(10807, p.apropriacao.adiantamentos.single().docEntry)
        assertEquals(BigDecimal("5200.00"), p.apropriacao.valorLiberado)
        assertEquals(BigDecimal("4700.00"), p.apropriacao.valorReapropriado)
        assertEquals(BigDecimal("500.00"), p.apropriacao.valorDisponivelOutrasNotas)
        assertEquals("2026-12-18", p.apropriacao.dataLancamentoCancelamento)
        assertEquals(0, BigDecimal("500.00").compareTo(p.selecao!!.valorDevolucao))
        assertTrue(p.avisos.any { it.contains("crédito do contrato") })
    }

    @Test
    fun `saldo que os adiantamentos nao cobrem vira aviso de baixa manual`() {
        val p = service.previa(658, 270040, admin, pedido())
        assertEquals(BigDecimal("4700.00"), p.apropriacao.valorReapropriado)
        assertTrue(p.avisos.any { it.contains("baixa manual") }, p.avisos.toString())
    }

    @Test
    fun `assinatura muda com o estado da apropriacao, com a selecao e com o fiscal`() {
        whenever(conciliacao.reclassificacao(any())).doReturn(Reclassificacao(1525641, "VFEC"))
        whenever(apropriacao.planejar(270040, 1525641, "VFEC")).doReturn(apropriado())
        val a = service.previa(658, 270040, admin, pedido()).assinatura
        assertEquals(a, service.previa(658, 270040, admin, pedido()).assinatura)
        whenever(apropriacao.planejar(270040, 1525641, "VFEC")).doReturn(apropriado(saque = "5100.00"))
        assertNotEquals(a, service.previa(658, 270040, admin, pedido()).assinatura)
        whenever(apropriacao.planejar(270040, 1525641, "VFEC")).doReturn(apropriado())
        val outro = PedidoDevolucaoEntrega("chave-0001", listOf(LinhaPedidoDevolucao(0, "RACAO", BigDecimal(11), listOf())))
        assertNotEquals(a, service.previa(658, 270040, admin, outro).assinatura)
        whenever(fiscal.resolver(any(), any())).doReturn(ParametrosFiscais("PRONTO", linhas = listOf(LinhaFiscalDevolucao(0, 9, "5202"))))
        assertNotEquals(a, service.previa(658, 270040, admin, pedido()).assinatura)
    }

    @Test
    fun `previa bloqueia fiscal pendente, pagamento conciliado, plano bloqueado e devolucao pendente`() {
        whenever(fiscal.resolver(any(), any())).doReturn(ParametrosFiscais("PENDENTE"))
        whenever(recons.contrapartidasReconciliacao(270040, 13)).doReturn(listOf(30, 24))
        whenever(apropriacao.planejar(270040, 1525641, "VFET")).doReturn(vazio.copy(bloqueios = listOf(Bloqueio("PERIODO_FECHADO", "fechado"))))
        whenever(conciliacao.devolucoesSemEstorno(270040)).doReturn(listOf(DevolucaoPendente(351000, "4400", "devolucao-entrega:270040:x")))
        val codigos = service.previa(658, 270040, admin).bloqueios.map { it.codigo }
        assertTrue(codigos.containsAll(listOf("FISCAL_PENDENTE", "CONCILIACAO_NAO_ESPERADA", "PERIODO_FECHADO", "DEVOLUCAO_PENDENTE")),
            codigos.toString())
    }

    @Test
    fun `previa sem reclassificacao ativa bloqueia em vez de quebrar`() {
        whenever(conciliacao.reclassificacao(any())).thenThrow(IllegalStateException("sem VFET"))
        val p = service.previa(658, 270040, admin)
        assertEquals(listOf("RECLASSIFICACAO"), p.bloqueios.map { it.codigo })
    }

    @Test
    fun `previa recusa outra filial e outro contrato`() {
        assertThrows<IllegalArgumentException> { service.previa(658, 270040, outraFilial) }
        assertThrows<IllegalArgumentException> { service.previa(659, 270040, admin) }
    }

    // ---------- execucao ----------

    private val gravada = Invoice("C1", null, listOf(), "2").also {
        it.docEntry = 351225; it.docNum = "4410"; it.U_venda_futura = 658; it.DocTotal = "500.00"
    }

    private fun posGravacao(apropriacaoNova: DocumentoGerado? = null, avisos: List<String> = listOf()) {
        whenever(creditNotes.getById(351225)).doReturn(odata(gravada))
        whenever(recons.reconciliacaoEntre(351225, 14, 270040, 13)).doReturn(listOf(RecomNum(901)))
        whenever(estorno.estornar(any(), eq(listOf(270040)), eq(true))).doReturn(JournalEntry(listOf(), "vfdv").also { it.JdtNum = 1549985 })
        whenever(apropriacao.fecharRedutora(any(), eq(1525641), any(), any(), eq("4410"), any(), any()))
            .doReturn(ResultadoRedutora(apropriacaoNova, if (apropriacaoNova == null) BigDecimal.ZERO else BigDecimal("4700.00"), avisos))
    }

    /** O batch grava: a partir dai a ORIN aparece pela operacao. */
    private fun gravaNoBatch(): org.mockito.kotlin.KArgumentCaptor<BatchList> {
        val lote = argumentCaptor<BatchList>()
        whenever(batch.run(lote.capture())).thenAnswer {
            whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(gravada)))
            listOf<Any>()
        }
        return lote
    }

    private fun assinaturaAtual(p: PedidoDevolucaoEntrega = pedido()) = service.previa(658, 270040, admin, p).assinatura

    @Test
    fun `nota nao apropriada - um changeset com marcas, R-AR e a ORIN, depois VFDV e conciliacoes`() {
        posGravacao()
        val lote = gravaNoBatch()
        val resultado = service.executar(658, 270040, pedido(assinaturaAtual()), operacao, admin)

        val itens = lote.firstValue.toList()
        assertEquals(listOf(BatchMethod.PATCH, BatchMethod.POST, BatchMethod.POST), itens.map { it.method })
        assertTrue(itens[0].payload is MarcasNotaDevolucao)
        assertEquals(mapOf("InternalReconciliationParams" to mapOf("ReconNum" to 900)), itens[1].payload)
        assertEquals(cancelarConciliacao, itens[1].service)
        val orin = itens[2].payload as DevolucaoEntregaPayload
        assertEquals("1", orin.U_conciliar_automatico)
        assertEquals(operacao, orin.U_operacao_portal)
        assertEquals(658, orin.U_venda_futura)
        val linha = orin.DocumentLines.single()
        assertEquals(13, linha.BaseType); assertEquals(270040, linha.BaseEntry); assertEquals(0, linha.BaseLine)
        assertEquals(9, linha.Usage); assertEquals("1202", linha.CFOPCode)

        verify(estorno).estornar(any(), eq(listOf(270040)), eq(true))
        verify(conciliacao).conciliar(270040, 1525641)
        verify(creditNotes).update("{ \"U_conciliar_automatico\" : \"0\"}", "351225")
        assertEquals(listOf("DEVOLUCAO", "VFDV"), resultado.documentos.map { it.tipo })
    }

    @Test
    fun `nota apropriada - cancela R-RED e a apropriacao com data de hoje, estorna o extra, volta o VFET e reapropria`() {
        whenever(conciliacao.reclassificacao(any())).doReturn(Reclassificacao(1525641, "VFEC"))
        val extra = ExtraPlano("SOBRA", 1537100, 0, BigDecimal("0.40"), false)
        whenever(apropriacao.planejar(270040, 1525641, "VFEC")).doReturn(apropriado(extras = listOf(extra)))
        whenever(lancamentos.getById("1537100")).doReturn(odata(JournalEntry(listOf(
            JournalEntryLines("2.1.2.001.00004", 0.40, 0.0, 2, "CC1", "CC2").also { it.ShortName = "C1"; it.Line_ID = 0 },
            JournalEntryLines("3.1.1.001.00009", 0.0, 0.40, 2, "CC1", "CC2").also { it.ShortName = "3.1.1.001.00009"; it.Line_ID = 1 },
        ), "Sobra adt NF 88001 Cont 658")))
        posGravacao(DocumentoGerado("APROPRIACAO", 275300, 9050), listOf("aviso"))
        val lote = gravaNoBatch()
        val resultado = service.executar(658, 270040, pedido(assinaturaAtual()), operacao, admin)

        val itens = lote.firstValue.toList()
        assertEquals(7, itens.size)
        assertEquals(mapOf("InternalReconciliationParams" to mapOf("ReconNum" to 900)), itens[1].payload)
        assertEquals(mapOf("InternalReconciliationParams" to mapOf("ReconNum" to 511000)), itens[2].payload)
        assertEquals(mapOf("Document" to mapOf("DocEntry" to 275000, "DocDate" to "2026-12-18")), itens[3].payload)
        assertEquals(cancelarNota, itens[3].service)
        val estornoExtra = itens[4].payload as JournalEntry
        assertEquals("AROU", estornoExtra.TransactionCode)
        assertEquals("88001", estornoExtra.Reference); assertEquals("1537100", estornoExtra.Reference2)
        assertEquals("2026-12-18", estornoExtra.ReferenceDate)
        assertTrue(estornoExtra.memo.startsWith("Estorno lanc 1537100"))
        assertTrue(estornoExtra.memo.length <= 50)
        assertEquals(listOf(0.0, 0.40), estornoExtra.journalEntryLines.map { it.debit })
        assertEquals(listOf("C1", null), estornoExtra.journalEntryLines.map { it.ShortName })
        assertEquals(TransactionCodeTypes.VFET, (itens[5].payload as UpdateTransactionCode).TransactionCode)
        assertTrue(itens[6].payload is DevolucaoEntregaPayload)

        verify(apropriacao).fecharRedutora(any(), eq(1525641), eq(operacao), eq(listOf(10807)), eq("4410"), any(), any())
        assertEquals(listOf("DEVOLUCAO", "VFDV", "APROPRIACAO_CANCELADA", "APROPRIACAO"), resultado.documentos.map { it.tipo })
        assertEquals(listOf("aviso"), resultado.avisos)
    }

    @Test
    fun `extra fora do formato conhecido para antes de gravar`() {
        whenever(conciliacao.reclassificacao(any())).doReturn(Reclassificacao(1525641, "VFEC"))
        whenever(apropriacao.planejar(270040, 1525641, "VFEC"))
            .doReturn(apropriado(extras = listOf(ExtraPlano("SOBRA", 1537100, 0, BigDecimal("0.40"), false))))
        whenever(lancamentos.getById("1537100")).doReturn(odata(JournalEntry(listOf(
            JournalEntryLines("2.1.2.001.00004", 0.55, 0.0, 2).also { it.ShortName = "C1"; it.Line_ID = 0 },
            JournalEntryLines("3.1.1.001.00009", 0.0, 0.55, 2).also { it.Line_ID = 1 },
        ), "x")))
        val p = pedido(assinaturaAtual())
        assertThrows<IllegalStateException> { service.executar(658, 270040, p, operacao, admin) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `previa diferente da confirmada ou ausente e PREVIA_DIVERGENTE sem gravar`() {
        val e = assertThrows<PreviaDivergenteException> { service.executar(658, 270040, pedido("0".repeat(32)), operacao, admin) }
        assertEquals("PREVIA_DIVERGENTE", e.codigo)
        assertThrows<PreviaDivergenteException> { service.executar(658, 270040, pedido(), operacao, admin) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `bloqueio na hora da operacao impede a emissao`() {
        val p = pedido(assinaturaAtual())
        whenever(fiscal.resolver(any(), any())).doReturn(ParametrosFiscais("PENDENTE", bloqueios = listOf(Bloqueio("FISCAL_PENDENTE", "pendente"))))
        val e = assertThrows<IllegalStateException> { service.executar(658, 270040, p, operacao, admin) }
        assertFalse(e is PreviaDivergenteException)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `SAP recusa o changeset - nada foi alterado e nada depois roda`() {
        whenever(batch.run(any<BatchList>())).thenAnswer { throw BatchRecusadoException("TN 88") }
        val e = assertThrows<IllegalStateException> { service.executar(658, 270040, pedido(assinaturaAtual()), operacao, admin) }
        assertTrue(e.message!!.contains("nada foi alterado"))
        verify(estorno, never()).estornar(any(), any(), any())
        verify(invoices, never()).update(any<String>(), any())
    }

    @Test
    fun `nova tentativa acha a devolucao da operacao e segue dos passos seguintes sem changeset`() {
        posGravacao()
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(gravada)))
        val resultado = service.executar(658, 270040, pedido(), operacao, admin)
        verify(batch, never()).run(any<BatchList>())
        verify(apropriacao).fecharRedutora(any(), eq(1525641), any(), eq(listOf()), eq("4410"), any(), any())
        assertEquals(listOf("DEVOLUCAO", "VFDV"), resultado.documentos.map { it.tipo })
    }

    @Test
    fun `selecao invalida e recusada antes de qualquer gravacao`() {
        val acima = PedidoDevolucaoEntrega("chave-0001", listOf(LinhaPedidoDevolucao(0, "RACAO", BigDecimal(61), listOf())),
            PreviaEsperada("x", BigDecimal.ZERO, BigDecimal.ZERO))
        assertThrows<IllegalArgumentException> { service.executar(658, 270040, acima, operacao, admin) }
        verify(batch, never()).run(any<BatchList>())
    }
}
