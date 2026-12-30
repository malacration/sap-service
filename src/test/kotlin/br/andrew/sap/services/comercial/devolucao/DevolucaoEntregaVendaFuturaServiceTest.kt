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
import br.andrew.sap.services.comercial.AdiantamentoContrato
import br.andrew.sap.services.comercial.AdiantamentoContratoService
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.devolucao.v2.AcoesDevolucaoServiceLayer
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoPlano
import br.andrew.sap.services.comercial.devolucao.v2.BaseValoresDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.Bloqueio
import br.andrew.sap.services.comercial.devolucao.v2.DespesaLinhaDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.DisponibilidadeDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.DevolucaoAnterior
import br.andrew.sap.services.comercial.devolucao.v2.ExtraPlano
import br.andrew.sap.services.comercial.devolucao.v2.FreteFiscalDevolucao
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
    private val adiantamentos = mock<AdiantamentoContratoService>()
    private val trava = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true)
    private val disponibilidade = mock<DisponibilidadeDevolucaoEntrega>()
    private val fiscal = mock<ParametrosFiscaisDevolucao>()
    private val apropriacao = mock<ApropriacaoDevolucaoService>()
    private val acoes = mock<AcoesDevolucaoServiceLayer>()
    private val batch = mock<BatchService>()
    private val lancamentos = mock<JournalEntriesService>()
    private val service = DevolucaoEntregaVendaFuturaService(invoices, creditNotes, recons, estorno, conciliacao, trava, adiantamentos,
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
        whenever(disponibilidade.casasQuantidade(270040)).doReturn(2)
        whenever(conciliacao.reclassificacao(any())).doReturn(Reclassificacao(1525641, "VFET"))
        whenever(conciliacao.devolucoesSemEstorno(270040)).doReturn(listOf())
        whenever(conciliacao.partidas(270040, 1525641)).doReturn(listOf())
        whenever(apropriacao.planejar(270040, 1525641, "VFET")).doReturn(vazio)
        whenever(recons.contrapartidasReconciliacao(270040, 13)).doReturn(listOf(30))
        whenever(recons.reconciliacaoEntre(270040, 13, 1525641, 30)).doReturn(listOf(RecomNum(900)))
        whenever(fiscal.resolver(any(), any())).doReturn(pronto)
        whenever(adiantamentos.classificar(658)).doReturn(listOf())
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
        assertTrue(p.avisos.any { "R$ 4.700,00 voltam para esta nota e R$ 500,00 ficam disponíveis" in it }, p.avisos.toString())
    }

    private fun adiantamento(total: String, apropriado: String = "0", status: String = "C", cancelado: String = "N", devolvido: Int = 0) =
        AdiantamentoContrato(1, 1, "20261222", BigDecimal(total), cancelado, status, BigDecimal(total), BigDecimal(apropriado), devolvido)

    @Test
    fun `adiantamento livre soma so o fechado do contrato, menos o que ja foi sacado`() {
        val fora = listOf(adiantamento("9000", status = "O"), adiantamento("9000", cancelado = "Y"), adiantamento("9000", devolvido = 1))
        fun avisos(vararg fechados: AdiantamentoContrato): List<String> {
            whenever(adiantamentos.classificar(658)).doReturn(fora + fechados)
            return service.previa(658, 270040, admin, pedido()).avisos
        }
        assertTrue(avisos(adiantamento("5000", "400"), adiantamento("100")).none { "baixa manual" in it }, "4700 cobrem 4700")
        assertTrue(avisos(adiantamento("5000", "400"), adiantamento("99.99")).any { "não cobrem" in it })
        // adiantamento sacado a mais desconta dos outros, como antes
        assertTrue(avisos(adiantamento("4700"), adiantamento("100", "100.01")).any { "não cobrem" in it })
        whenever(adiantamentos.classificar(658)).thenThrow(IllegalStateException("odbc fora"))
        assertTrue(service.previa(658, 270040, admin, pedido()).avisos.any { "Não foi possível conferir os adiantamentos livres" in it })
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
        it.docEntry = 351225; it.docNum = "4410"; it.U_venda_futura = 658; it.DocTotal = "500.00"; it.U_vf_contexto = "v1|0|0|"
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
        assertEquals(null, linha.Usage); assertEquals(null, linha.CFOPCode)

        verify(estorno).estornar(any(), eq(listOf(270040)), eq(true))
        verify(conciliacao).conciliar(270040, 1525641)
        verify(creditNotes).update("{ \"U_conciliar_automatico\" : \"0\"}", "351225")
        assertEquals(listOf("DEVOLUCAO", "VFDV"), resultado.documentos.map { it.tipo })
    }

    private val completo = ParametrosFiscais("PRONTO", 88, 2, "39",
        listOf(LinhaFiscalDevolucao(0, 9, "1201", BigDecimal("50.00"), BigDecimal("48.00"), "500.05",
            listOf(DespesaLinhaDevolucao(1, 2, BigDecimal("12.34"))))),
        naturezaOperacao = "DEVOLUÇÃO", notaReferenciada = 270040, anexo = 777,
        frete = FreteFiscalDevolucao(1, 3, BigDecimal("90.00"), BigDecimal("75.00")))

    @Test
    fun `payload leva so o que o SAP nao deriva da nota`() {
        whenever(fiscal.resolver(any(), any())).doReturn(completo)
        posGravacao()
        val lote = gravaNoBatch()
        service.executar(658, 270040, pedido(assinaturaAtual()), operacao, admin)
        val json = OData().mapper.readTree(OData().mapper.writeValueAsString(lote.firstValue.toList().last().payload))
        val nomes = json.propertyNames().toList()
        assertEquals(nomes.size, nomes.map { it.lowercase() }.distinct().size, nomes.toString())
        assertEquals("DEVOLUÇÃO", json["U_TX_NatOp"].asString())
        assertEquals("""[{"RefDocEntr":270040,"RefObjType":"rot_SalesInvoice"}]""", json["DocumentReferences"].toString())
        assertEquals(777, json["AttachmentEntry"].asInt())
        assertEquals(1, json["U_entrega_vf"].asInt()); assertEquals(1, json["U_vf_estornada"].asInt())
        val despesa = json["DocumentAdditionalExpenses"].single()
        assertEquals(listOf(1, 270040, 3, 13), listOf("ExpenseCode", "BaseDocEntry", "BaseDocLine", "BaseDocType").map { despesa[it].asInt() })
        assertEquals(90.0, despesa["LineTotal"].asDouble()); assertEquals(75.0, despesa["U_frete_negociado"].asDouble())
        val linha = json["DocumentLines"].single()
        assertEquals("500.05", linha["WarehouseCode"].asString())
        assertEquals(50.0, linha["U_preco_negociado"].asDouble()); assertEquals(48.0, linha["U_preco_base"].asDouble())
        assertEquals("""[{"ExpenseCode":1,"LineTotal":12.34,"BaseGroup":2}]""", linha["DocumentLineAdditionalExpenses"].toString())
        assertEquals(1, linha.propertyNames().count { it.equals("DocumentLineAdditionalExpenses", ignoreCase = true) })
        listOf("SequenceCode", "SequenceModel").forEach { assertFalse(json.has(it), it) }
        listOf("CFOPCode", "Usage", "TaxCode").forEach { assertFalse(linha.has(it), it) }
    }

    @Test
    fun `assinatura muda com cada parametro fiscal enviado`() {
        fun com(f: ParametrosFiscais): String { whenever(fiscal.resolver(any(), any())).doReturn(f); return assinaturaAtual() }
        val variantes = listOf(completo, completo.copy(naturezaOperacao = "OUTRA"), completo.copy(notaReferenciada = null),
            completo.copy(anexo = null), completo.copy(frete = null), completo.copy(frete = completo.frete!!.copy(negociado = null)),
            completo.copy(frete = completo.frete!!.copy(linha = 4)),
            completo.copy(linhas = completo.linhas.map { it.copy(deposito = null) }),
            completo.copy(linhas = completo.linhas.map { it.copy(despesas = listOf()) }),
            completo.copy(linhas = completo.linhas.map { it.copy(precoBase = null) }),
            completo.copy(linhas = completo.linhas.map { it.copy(precoNegociado = BigDecimal("51.00")) }))
        assertEquals(variantes.size, variantes.map { com(it) }.distinct().size)
        assertEquals(com(completo), com(completo))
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
        assertEquals("v1|275000|9001|10807", (itens[6].payload as DevolucaoEntregaPayload).U_vf_contexto)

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
    fun `previa mostra o frete que sera enviado, e a confirmacao dela vale ate o frete mudar`() {
        fun comFrete(valor: String) = pronto.copy(frete = FreteFiscalDevolucao(1, 0, BigDecimal(valor), null))
        whenever(fiscal.resolver(any(), any())).doReturn(comFrete("6.85"))
        val p = service.previa(658, 270040, admin, pedido())
        assertEquals(BigDecimal("6.85"), p.selecao!!.valorFrete)
        assertEquals(BigDecimal("506.85"), p.selecao!!.valorDevolucao)
        assertEquals(BigDecimal("4693.15"), p.apropriacao.valorReapropriado)

        // another return in between moves the cent: refused before writing
        whenever(fiscal.resolver(any(), any())).doReturn(comFrete("6.86"))
        assertThrows<PreviaDivergenteException> { service.executar(658, 270040, pedido(p.assinatura), operacao, admin) }
        verify(batch, never()).run(any<BatchList>())

        // same freight: goes past the signature and is sent
        whenever(fiscal.resolver(any(), any())).doReturn(comFrete("6.85"))
        whenever(batch.run(any<BatchList>())).thenAnswer { throw BatchRecusadoException("parou no envio") }
        val e = assertThrows<IllegalStateException> { service.executar(658, 270040, pedido(p.assinatura), operacao, admin) }
        assertTrue(e.message!!.contains("parou no envio"), e.message)
    }

    @Test
    fun `bloqueio na hora da operacao impede a emissao`() {
        val p = pedido(assinaturaAtual())
        whenever(fiscal.resolver(any(), any())).doReturn(ParametrosFiscais("PENDENTE", bloqueios = listOf(Bloqueio("FISCAL_PENDENTE", "pendente"))))
        val e = assertThrows<IllegalStateException> { service.executar(658, 270040, p, operacao, admin) }
        assertFalse(e is PreviaDivergenteException)
        assertEquals("NADA_GRAVADO", (e as br.andrew.sap.services.comercial.operacao.ErroComCodigo).codigo)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `SAP recusa o changeset - nada foi alterado e nada depois roda`() {
        whenever(batch.run(any<BatchList>())).thenAnswer { throw BatchRecusadoException("TN 88") }
        val e = assertThrows<IllegalStateException> { service.executar(658, 270040, pedido(assinaturaAtual()), operacao, admin) }
        assertTrue(e.message!!.contains("nada foi alterado"))
        assertEquals("NADA_GRAVADO", (e as br.andrew.sap.services.comercial.operacao.ErroComCodigo).codigo)
        verify(estorno, never()).estornar(any(), any(), any())
        verify(invoices, never()).update(any<String>(), any())
    }

    @Test
    fun `falha depois da orin registrada exige retomar mesma confirmacao`() {
        posGravacao()
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(gravada)))
        whenever(estorno.estornar(any(), any(), any())).thenThrow(IllegalStateException("acerto recusado"))
        val erro = assertThrows<DevolucaoGravadaParcialException> { service.executar(658, 270040, pedido(), operacao, admin) }
        assertEquals("GRAVADO_PARCIAL", erro.codigo)
        assertTrue(erro.message!!.contains("mesma confirmação"))
    }

    @Test
    fun `timeout ao enviar o changeset tem resultado incerto`() {
        whenever(batch.run(any<BatchList>())).thenThrow(org.springframework.web.client.ResourceAccessException("timeout"))
        val erro = assertThrows<DevolucaoResultadoIncertoException> { service.executar(658, 270040, pedido(assinaturaAtual()), operacao, admin) }
        assertEquals("RESULTADO_INCERTO", erro.codigo)
    }

    @Test
    fun `sem conexao no envio nada foi gravado, mas sem conexao ao conferir depois dele e incerto`() {
        val semConexao = org.springframework.web.client.ResourceAccessException("I/O error", java.net.ConnectException("Connection refused"))
        whenever(batch.run(any<BatchList>())).thenThrow(semConexao).thenReturn(listOf())
        assertEquals("NADA_GRAVADO", assertThrows<br.andrew.sap.services.abstracts.SapIndisponivelException> { service.executar(658, 270040, pedido(assinaturaAtual()), operacao, admin) }.codigo)
        val pedido = pedido(assinaturaAtual())
        whenever(batch.run(any<BatchList>())).thenAnswer { whenever(creditNotes.get(any<Filter>())).thenThrow(semConexao); listOf<br.andrew.sap.services.batch.BatchResponse>() }
        assertThrows<DevolucaoResultadoIncertoException> { service.executar(658, 270040, pedido, operacao, admin) }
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
    fun `o historico da devolucao e gravado antes da marca que encerra a operacao`() {
        posGravacao()
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(gravada)))
        val historico = mock<br.andrew.sap.services.rastreio.HistoricoContratoService>().also { service.historico = it }
        whenever(creditNotes.update(any<String>(), any())).thenThrow(RuntimeException("parou"))
        assertThrows<DevolucaoGravadaParcialException> { service.concluir(658, 270040, operacao, admin) }
        verify(historico).registrar(eq(658), eq(br.andrew.sap.model.self.vendafutura.TipoEventoContrato.ENTREGA_DEVOLVIDA),
            org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.anyOrNull(), any())
    }

    @Test
    fun `concluir termina a devolucao gravada sem a confirmacao original e nunca emite outra`() {
        posGravacao()
        assertThrows<DevolucaoNaoGravadaException> { service.concluir(658, 270040, operacao, papelFilial2) }
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(gravada)))
        assertEquals(listOf("DEVOLUCAO", "VFDV"), service.concluir(658, 270040, operacao, papelFilial2).documentos.map { it.tipo })
        verify(creditNotes).update(any<String>(), eq("351225"))
        verify(batch, never()).run(any<BatchList>())
        assertThrows<IllegalArgumentException> { service.concluir(658, 270040, operacao, outraFilial) }
    }

    @Test
    fun `chave antiga de devolucao ja concluida devolve o documento e nao refaz nada`() {
        posGravacao()
        val historico = mock<br.andrew.sap.services.rastreio.HistoricoContratoService>().also { service.historico = it }
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(gravada)))
        fun marca(valor: String) = whenever(creditNotes.getById(351225)).doReturn(
            OData(linkedMapOf("value" to OData().mapper.writeValueAsString(gravada).replaceFirst("{", "{\"U_conciliar_automatico\":\"$valor\","))))
        marca("0")
        listOf(service.executar(658, 270040, pedido(), operacao, admin), service.concluir(658, 270040, operacao, admin)).forEach {
            assertEquals(listOf("DEVOLUCAO" to 351225), it.documentos.map { d -> d.tipo to d.docEntry })
        }
        verify(batch, never()).run(any<BatchList>())
        verify(estorno, never()).estornar(any(), any(), any())
        verify(conciliacao, never()).conciliar(any(), any())
        verify(apropriacao, never()).fecharRedutora(any(), any(), any(), any(), any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any())
        org.mockito.Mockito.verifyNoInteractions(historico)

        // ainda marcada: segue dos passos que faltam
        marca("1")
        service.executar(658, 270040, pedido(), operacao, admin)
        verify(apropriacao).fecharRedutora(any(), any(), any(), any(), any(), any(), any())
    }

    @Test
    fun `pendente e lida do SAP, so para a filial, e mais de uma para`() {
        assertEquals(null, service.pendente(658, 270040, papelFilial2))
        val uma = DevolucaoPendente(351225, "4410", operacao, 2)
        whenever(conciliacao.devolucoesDoPortalPendentes(658, 270040)).doReturn(listOf(uma))
        assertEquals(operacao, service.pendente(658, 270040, papelFilial2)?.operacao)
        assertEquals(operacao, service.pendente(658, 270040, admin)?.operacao)
        assertThrows<IllegalArgumentException> { service.pendente(658, 270040, outraFilial) }
        whenever(conciliacao.devolucoesDoPortalPendentes(658, 270040)).doReturn(listOf(uma, uma))
        assertTrue("4410" in assertThrows<IllegalStateException> { service.pendente(658, 270040, admin) }.message!!)
    }

    @Test
    fun `retomada recupera apropriacao cancelada e ordem dos adiantamentos`() {
        posGravacao()
        gravada.U_vf_contexto = "v1|275000|9001|10807,10808"
        whenever(creditNotes.getById(351225)).doReturn(odata(gravada))
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(gravada)))
        val resultado = service.executar(658, 270040, pedido(), operacao, admin)
        verify(apropriacao).fecharRedutora(any(), eq(1525641), eq(operacao), eq(listOf(10807, 10808)), eq("4410"), any(), any())
        assertTrue(resultado.documentos.any { it.tipo == "APROPRIACAO_CANCELADA" && it.docEntry == 275000 })
    }

    @Test
    fun `devolucao antiga sem contexto nao reapropria automaticamente`() {
        gravada.U_vf_contexto = null
        whenever(creditNotes.getById(351225)).doReturn(odata(gravada))
        whenever(creditNotes.get(any<Filter>())).doReturn(odata(listOf(gravada)))
        val erro = assertThrows<DevolucaoGravadaParcialException> { service.executar(658, 270040, pedido(), operacao, admin) }
        assertEquals("GRAVADO_PARCIAL", erro.codigo)
        verify(apropriacao, never()).fecharRedutora(any(), any(), any(), any(), any(), any(), any())
    }

    @Test
    fun `selecao invalida e recusada antes de qualquer gravacao`() {
        val acima = PedidoDevolucaoEntrega("chave-0001", listOf(LinhaPedidoDevolucao(0, "RACAO", BigDecimal(61), listOf())),
            PreviaEsperada("x", BigDecimal.ZERO, BigDecimal.ZERO))
        assertThrows<IllegalArgumentException> { service.executar(658, 270040, acima, operacao, admin) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `a devolucao que fecha a nota manda o LineTotal que falta, igual a previa`() {
        // 60 x 92,5555 = 5553,33; os primeiros 30 voltaram por 2776,67 e o SAP faria 2776,67 de novo
        whenever(invoices.getById(270040)).doReturn(odata(nota().also { it.DocTotal = "5553.33" }))
        whenever(disponibilidade.consultar(eq(658), eq(270040), any())).doReturn(ItensDevolucao(658, 270040, "88001", "v1", listOf(
            LinhaDisponivelDevolucao(0, "RACAO", "Racao", "SC", false, BigDecimal(60), BigDecimal(30), BigDecimal(30), BigDecimal("92.5555"), listOf()),
        ), listOf(), BaseValoresDevolucao(2, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, listOf(ValorLinhaDevolucao(0,
            BigDecimal("5553.33"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal("92.5555"), BigDecimal.ZERO, BigDecimal.ZERO)))))
        whenever(apropriacao.planejar(270040, 1525641, "VFET"))
            .doReturn(vazio.copy(devolucoes = listOf(DevolucaoAnterior(351000, "4400", BigDecimal("2776.67"), null))))
        fun trinta(previa: PreviaEsperada? = null) = PedidoDevolucaoEntrega("chave-0001", listOf(LinhaPedidoDevolucao(0, "RACAO", BigDecimal(30), listOf())), previa)
        val p = service.previa(658, 270040, admin, trinta())
        assertTrue(p.bloqueios.isEmpty(), p.bloqueios.toString())
        assertEquals(BigDecimal("2776.66"), p.selecao!!.valorDevolucao)
        assertEquals(0, p.apropriacao.valorReapropriado.signum())

        posGravacao()
        val lote = gravaNoBatch()
        service.executar(658, 270040, trinta(PreviaEsperada(p.assinatura, p.selecao!!.valorDevolucao, BigDecimal.ZERO)), operacao, admin)
        val linha = OData().mapper.readTree(OData().mapper.writeValueAsString(lote.firstValue.toList().last().payload))["DocumentLines"].single()
        assertEquals(2776.66, linha["LineTotal"].asDouble())
        assertFalse(linha.has("UnitPrice")); assertFalse(linha.has("DiscountPercent"))
    }

    @Test
    fun `entrega apropriada de mes bloqueado e devolvida sem trocar o codigo do lancamento`() {
        whenever(conciliacao.reclassificacao(any())).doReturn(Reclassificacao(1525641, "VFEC"))
        whenever(apropriacao.planejar(270040, 1525641, "VFEC")).doReturn(apropriado())
        whenever(apropriacao.mesBloqueado(1525641)).doReturn(true)
        posGravacao(DocumentoGerado("APROPRIACAO", 275300, 9050), listOf())
        val lote = gravaNoBatch()
        service.executar(658, 270040, pedido(assinaturaAtual()), operacao, admin)
        val itens = lote.firstValue.toList()
        assertTrue(itens.none { it.payload is UpdateTransactionCode })
        assertEquals(cancelarNota, itens[3].service)
        assertTrue(itens.last().payload is DevolucaoEntregaPayload)
    }
}
