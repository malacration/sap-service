package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Parameter
import org.springframework.data.domain.Pageable
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.self.vendafutura.VinculoAdiantamentoLog
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.security.liberacao.Solicitante
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal

class DevolucaoAdiantamentoServiceTest {
    private val downPayments = mock<DownPaymentService>()
    private val candidatos = mock<CandidatosVinculoAdiantamentoService>()
    private val boletos = mock<StatusBoletoAdiantamentoService>()
    private val pix = mock<PixPaymentVerificationService>()
    private val creditNotes = mock<CreditNotesService>()
    private val logs = mock<VinculoAdiantamentoLogService>()
    private val batch = mock<BatchService>()
    private val sql = mock<SqlQueriesService>()
    private val service = DevolucaoAdiantamentoService(downPayments, candidatos, boletos, ConferenciaPixAdiantamento(pix), creditNotes, logs, batch, sql,
        TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true))
    private val solicitante = Solicitante("7", "Financeiro")

    private fun snapshot(pago: String = "0") = SnapshotCandidatoVinculo(3, 30, "2026-12-01", "C1", 1, BigDecimal("500.00"),
        BigDecimal(pago), BigDecimal(pago), false, true, "CONTA", 1, false, BigDecimal.ZERO, 1, 1, 0, BigDecimal(pago), 0, 0, false)

    private fun odpi(contrato: Int? = 1, pix: String = "") {
        val vinculo = contrato?.let { "\"U_venda_futura\":$it," } ?: ""
        whenever(downPayments.getById(3)).thenReturn(OData(linkedMapOf("value" to
            """{$vinculo"DocEntry":3,"DocNum":"30","DocTotal":"500.00","CardCode":"C1","BPL_IDAssignedToInvoice":"1",
               "DocumentLines":[],"DocumentInstallments":[{"InstallmentId":1,"Total":500.0$pix}]}""")))
    }

    private fun semDevolucao() = whenever(sql.execute(eq("devolucao-adiantamento.sql"), any<Parameter>())).thenReturn(null)

    private fun cenarioOk() {
        odpi()
        semDevolucao()
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot()))
        whenever(boletos.consultar(3, 1)).thenReturn(listOf(StatusBoletoAdiantamento("123", "Cancelado")))
        whenever(downPayments.devolucaoAdiantamentoVendaFutura(any())).thenAnswer { CreditNotes(it.arguments[0] as Document) }
    }

    @Test
    fun `devolve com desvinculo, ORIN sequencia cancelado e auditoria no mesmo changeset`() {
        cenarioOk()
        service.executar(1, 3, solicitante)
        val lote = argumentCaptor<BatchList>()
        verify(batch).run(lote.capture())
        val itens = lote.firstValue.toList()
        assertEquals(listOf(BatchMethod.PATCH, BatchMethod.POST, BatchMethod.POST), itens.map { it.method })
        assertTrue(itens[0].payload is DownPaymentUnsetVendaFutura)
        val orin = itens[1].payload as CreditNotes
        assertEquals(1, orin.SequenceCode)
        assertEquals(3, orin.U_TX_DocEntryRef)
        assertEquals(203, orin.U_TX_DocTypeRef)
        assertTrue(orin.comments!!.contains("Financeiro"))
        val log = itens[2].payload as VinculoAdiantamentoLog
        assertEquals("DEVOLUCAO", log.U_Tipo)
        assertEquals("7", log.U_UsuarioId)
    }

    @Test
    fun `historico registra a devolucao depois do changeset, com Code fixo pelo adiantamento`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        cenarioOk()
        service.executar(1, 3, solicitante)
        val linha = historico.linhas().single()
        assertEquals("ADIANTAMENTO_DEVOLVIDO", linha.U_Tipo)
        assertEquals("ADIANTAMENTO_DEVOLVIDO-ODPI-3-C1", linha.Code)
        assertEquals(1, linha.U_Contrato)
        assertEquals(30, linha.U_DocNum)
        assertEquals(500.0, linha.U_Valor)
    }

    /** O encerramento e a equalizacao leem "sem conexao" como nada gravado: a leitura depois do changeset nao pode sair assim. */
    @Test
    fun `sem conexao ao ler a devolucao ja gravada e resultado incerto, nunca nada gravado`() {
        cenarioOk()
        whenever(batch.run(any<BatchList>())).thenAnswer {
            whenever(sql.execute(eq("devolucao-adiantamento.sql"), any<Parameter>())).thenThrow(org.springframework.web.client.ResourceAccessException("I/O error", java.net.ConnectException("Connection refused")))
            listOf<br.andrew.sap.services.batch.BatchResponse>()
        }
        val andamento = br.andrew.sap.services.comercial.operacao.AndamentoOperacao()
        val erro = assertThrows<Exception> { andamento.gravar { service.executar(1, 3, solicitante) } }
        assertEquals("RESULTADO_INCERTO", (andamento.falha(erro, "") as br.andrew.sap.services.comercial.operacao.ErroComCodigo).codigo)
    }

    @Test
    fun `changeset recusado nao registra historico`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        cenarioOk()
        whenever(batch.run(any<BatchList>())).thenThrow(RuntimeException("SAP recusou"))
        assertThrows<RuntimeException> { service.executar(1, 3, solicitante) }
        assertTrue(historico.linhas().isEmpty())
    }

    @Test
    fun `nova tentativa de devolucao ja feita repete o mesmo Code (o SAP descarta a segunda linha)`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        jaDevolvido(comentarioOrin = "Substituido pelo adiantamento 70 (DocEntry 7) no contrato 1")
        service.executar(1, 3, solicitante)
        assertEquals(listOf("ADIANTAMENTO_DEVOLVIDO-ODPI-3-C1"), historico.linhas().map { it.Code })
    }

    private fun jaDevolvido(auditoria: String = "[]", comentarioOrin: String? = null) {
        odpi(contrato = null)
        whenever(sql.execute(eq("devolucao-adiantamento.sql"), any<Parameter>()))
            .thenReturn(OData(linkedMapOf("value" to """[{"DocEntry":90}]""")))
        whenever(logs.get(any<Filter>(), any<Pageable>())).thenReturn(OData(linkedMapOf("value" to auditoria)))
        val comentario = comentarioOrin?.let { ",\"Comments\":\"$it\"" } ?: ""
        whenever(creditNotes.getById(90)).thenReturn(OData(linkedMapOf("value" to
            """{"DocEntry":90,"DocNum":"900","CardCode":"C1","DocDueDate":"2026-12-16","BPL_IDAssignedToInvoice":"1","DocumentLines":[]$comentario}""")))
    }

    @Test
    fun `ja devolvido e desvinculado devolve a ORIN existente sem gravar quando a auditoria do contrato lista o adiantamento`() {
        jaDevolvido(auditoria = """[{"Code":"DA1-3-x","U_Contrato":1,"U_Tipo":"DEVOLUCAO","U_Antigos":"[{\"docEntry\":3,\"docNum\":\"30\"}]",
            "U_Saldo":500,"U_Diferenca":0,"U_Usuario":"F","U_UsuarioId":"7","U_Data":"2026-12-16","U_Hora":"10:00"}]""")
        val docs = service.executar(1, 3, solicitante)
        verify(batch, never()).run(any<BatchList>())
        assertEquals(90, docs.single().docEntry)
    }

    @Test
    fun `ja devolvido com ORIN que cita o contrato tambem conta como deste contrato`() {
        jaDevolvido(comentarioOrin = "Substituido pelo adiantamento 70 (DocEntry 7) no contrato 1")
        assertEquals(90, service.executar(1, 3, solicitante).single().docEntry)
    }

    @Test
    fun `ja devolvido por outro contrato e recusado`() {
        jaDevolvido(comentarioOrin = "Adiantamento 30 devolvido no portal por F em 2026-12-16 10:00 (contrato 12)")
        val e = assertThrows<IllegalStateException> { service.executar(1, 3, solicitante) }
        assertTrue(e.message!!.contains("não por este contrato"))
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `codigo de auditoria muda a cada operacao`() {
        cenarioOk()
        service.executar(1, 3, solicitante)
        val lote = argumentCaptor<BatchList>()
        verify(batch).run(lote.capture())
        val code = (lote.firstValue.toList()[2].payload as VinculoAdiantamentoLog).Code
        assertTrue(code.matches(Regex("DA1-3-\\d{15}")), code)
    }

    @Test
    fun `adiantamento de outro contrato ou pago nao e devolvido`() {
        cenarioOk()
        val saldo = mock<SaldoContratoVendaFuturaService>()
        val contratos = mock<ContratoVendaFuturaService>()
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to
            """{"DocEntry":1,"U_status":"entregue","U_cardCode":"","U_cardName":"","AR_CF_LINHACollection":[]}""")))
        service.saldo = saldo
        service.contratos = contratos
        odpi(contrato = 2)
        assertThrows<IllegalStateException> { service.executar(1, 3, solicitante) }
        odpi()
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot(pago = "10.00")))
        val e = assertThrows<IllegalStateException> { service.executar(1, 3, solicitante) }
        assertTrue(e.message!!.contains("possui pagamento"))
        verify(saldo, times(2)).exigirNaoEncerrado(any())
        verifyNoMoreInteractions(saldo)
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `devolucao aceita reabre o contrato com saldo uma vez, antes do changeset`() {
        cenarioOk()
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            mapOf("Item" to "A", "Contratado" to "5", "Entregue" to "1", "Reservado" to "0"))))
        val status = mock<StatusContratoVendaFuturaService>()
        val contratos = mock<ContratoVendaFuturaService>()
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to
            """{"DocEntry":1,"U_status":"entregue","U_cardCode":"","U_cardName":"","AR_CF_LINHACollection":[]}""")))
        service.saldo = SaldoContratoVendaFuturaService(odbc, status, mock())
        service.contratos = contratos
        service.executar(1, 3, solicitante)
        inOrder(status, batch) {
            verify(status).atualizar(eq(1), eq(Status.aberto), eq(Status.entregue), anyOrNull(), anyOrNull())
            verify(batch).run(any<BatchList>())
        }
    }

    @Test
    fun `boleto ativo ou banco fora do ar bloqueia`() {
        cenarioOk()
        whenever(boletos.consultar(3, 1)).thenReturn(listOf(StatusBoletoAdiantamento("123", "Aguardando Cancelamento")))
        assertTrue(assertThrows<IllegalStateException> { service.executar(1, 3, solicitante) }.message!!.contains("Aguardando Cancelamento"))
        doThrow(RuntimeException("odbc")).whenever(boletos).consultar(3, 1)
        assertTrue(assertThrows<IllegalStateException> { service.executar(1, 3, solicitante) }.message!!.contains("Não foi possível consultar o boleto"))
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `pix pago e baixado e o adiantamento nao e devolvido, banco sem resposta recusa`() {
        cenarioOk()
        odpi(pix = ",\"U_pix_reference\":\"abc\",\"U_pix_consultar_ate\":\"2999-01-01T00:00:00-03:00\"")
        whenever(pix.verificaPixEhBaixa(any<Document>(), any())).thenReturn(Transaction("abc").also { it.paid = true })
        assertTrue(assertThrows<IllegalStateException> { service.executar(1, 3, solicitante) }.message!!.contains("foi pago"))
        whenever(pix.verificaPixEhBaixa(any<Document>(), any())).thenThrow(RuntimeException("banco"))
        assertTrue(assertThrows<IllegalStateException> { service.executar(1, 3, solicitante) }.message!!.contains("Não foi possível consultar o PIX"))
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `pix valido e nao pago nao impede devolver`() {
        cenarioOk()
        odpi(pix = ",\"U_pix_reference\":\"abc\",\"U_pix_consultar_ate\":\"2999-01-01T00:00:00-03:00\"")
        whenever(pix.verificaPixEhBaixa(any<Document>(), any())).thenReturn(Transaction("abc"))
        service.executar(1, 3, solicitante)
        verify(batch).run(any<BatchList>())
    }

    @Test
    fun `pix expirado e nao pago permite devolver`() {
        cenarioOk()
        odpi(pix = ",\"U_pix_reference\":\"abc\",\"U_pix_consultar_ate\":\"2000-01-01T00:00:00-03:00\"")
        whenever(pix.verificaPixEhBaixa(any<Document>(), any())).thenReturn(Transaction("abc"))
        service.executar(1, 3, solicitante)
        verify(batch).run(any<BatchList>())
    }

    @Test
    fun `adiantamento travado por outra operacao ou desvinculado antes do changeset nao e devolvido`() {
        cenarioOk()
        val trava = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true)
        val comTrava = DevolucaoAdiantamentoService(downPayments, candidatos, boletos, ConferenciaPixAdiantamento(pix), creditNotes, logs,
            batch, sql, trava)
        trava.executarAdiantamentos(listOf(3)) {
            assertThrows<ContratoOcupadoException> { comTrava.executar(1, 3, solicitante) }
        }
        verify(batch, never()).run(any<BatchList>())

        val vinculado = downPayments.getById(3)
        whenever(downPayments.getById(3)).thenReturn(vinculado, OData(linkedMapOf("value" to
            """{"U_venda_futura":2,"DocEntry":3,"DocNum":"30","DocTotal":"500.00","CardCode":"C1","BPL_IDAssignedToInvoice":"1",
               "DocumentLines":[],"DocumentInstallments":[{"InstallmentId":1,"Total":500.0}]}""")))
        assertThrows<IllegalStateException> { service.executar(1, 3, solicitante) }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `bloqueios do banco - um aviso por boleto ativo ou nao consultado, em uma consulta so`() {
        fun aberto(n: Int) = AdiantamentoContrato(n, n, "2027-01-01", BigDecimal("500"), "N", "O", BigDecimal.ZERO, BigDecimal.ZERO, 0)
        val lista = listOf(aberto(1), aberto(2), aberto(3))
        whenever(boletos.consultarVarios(listOf(1, 2, 3), 1)).thenReturn(mapOf(
            1 to Result.success(listOf(StatusBoletoAdiantamento("11", "Cancelado"))),
            2 to Result.success(listOf(StatusBoletoAdiantamento("22", "Confirmado"))),
            3 to Result.failure(BoletoNaoVerificadoException("fora do ar"))))
        assertEquals(listOf(
            "Adiantamento Nº 2: boleto ativo no banco (Confirmado, nosso número 22). Peça o cancelamento na cobrança e tente novamente.",
            "Adiantamento Nº 3: não foi possível consultar o boleto no BankPlus (fora do ar)"), service.bloqueiosDoBanco(lista, 1))
        whenever(boletos.consultarVarios(any(), any())).thenThrow(RuntimeException("odbc"))
        assertEquals(3, service.bloqueiosDoBanco(lista, 1).size)
    }
}
