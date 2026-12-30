package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.self.vendafutura.VinculoAdiantamentoLog
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.security.liberacao.Solicitante
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.model.uzzipay.Transaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal

class VinculoAdiantamentoServiceTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val classificacao = mock<AdiantamentoContratoService>()
    private val candidatos = mock<CandidatosVinculoAdiantamentoService>()
    private val boletos = mock<StatusBoletoAdiantamentoService>()
    private val downPayments = mock<DownPaymentService>()
    private val creditNotes = mock<CreditNotesService>()
    private val logs = mock<VinculoAdiantamentoLogService>()
    private val batch = mock<BatchService>()
    private val sql = mock<SqlQueriesService>()
    private val factory = VinculoAdiantamentoBatchFactory(downPayments, creditNotes, logs)
    private val trava = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true)
    private val solicitante = Solicitante("7", "Financeiro")
    private val pixBanco = mock<PixPaymentVerificationService>()

    private fun service(fallback: Boolean = true) = VinculoAdiantamentoService(contratos, classificacao, candidatos, boletos,
        downPayments, creditNotes, factory, logs, batch, sql, trava, ConferenciaPixAdiantamento(pixBanco), BigDecimal("0.10"),
        BigDecimal("1.00"), fallback)

    private fun contrato(status: Status = Status.aberto) {
        val c = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1; it.U_status = status }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(c))))
    }

    private fun snapshot(entry: Int, total: String, contrato: Int? = null, pago: String = total, aberto: Boolean = false,
                         transId: Int? = 50, lancamento: Boolean = true) =
        SnapshotCandidatoVinculo(entry, entry * 10, "2026-12-0$entry", "C1", 1, BigDecimal(total), BigDecimal(pago), BigDecimal(pago),
            false, aberto, "1.1.2.001.00001", contrato, false, BigDecimal.ZERO, 1, if (BigDecimal(pago) >= BigDecimal(total)) 0 else 1, 0,
            BigDecimal(pago), 0, 0, false, transId, lancamento, "1.1.2.001.00001")

    private fun odpi(entry: Int, total: String, tipo: String? = "dptInvoice", pix: String = "", contrato: Int? = null) =
        whenever(downPayments.getById(entry)).thenReturn(odpiOData(entry, total, tipo, pix, contrato))

    private fun odpiOData(entry: Int, total: String, tipo: String? = "dptInvoice", pix: String = "", contrato: Int? = null): OData {
        val tipoJson = tipo?.let { "\"DownPaymentType\":\"$it\"," } ?: ""
        val vinculo = contrato?.let { "\"U_venda_futura\":$it," } ?: ""
        return OData(linkedMapOf("value" to
            """{$tipoJson$vinculo"DocEntry":$entry,"DocNum":"${entry * 10}","DocTotal":"$total","CardCode":"C1","BPL_IDAssignedToInvoice":"1",
               "DocumentLines":[],"DocumentInstallments":[{"InstallmentId":1,"Total":$total$pix}]}"""))
    }

    private fun aberto(entry: Int, total: String) =
        AdiantamentoContrato(entry, entry * 10, "20270110", BigDecimal(total), "N", "O", BigDecimal.ZERO, BigDecimal.ZERO, 0)

    private fun cenarioSubstituicao() {
        contrato()
        whenever(classificacao.classificar(1)).thenReturn(listOf(aberto(3, "1000.00")))
        whenever(candidatos.consultar(1)).thenReturn(listOf(
            snapshot(3, "1000.00", contrato = 1, pago = "0", aberto = true),
            snapshot(7, "1000.00")))
        whenever(boletos.consultar(3, 1)).thenReturn(listOf(StatusBoletoAdiantamento("123", "Cancelado")))
        odpi(3, "1000.00", contrato = 1)
        odpi(7, "1000.00")
        whenever(downPayments.devolucaoAdiantamentoVendaFutura(any())).thenAnswer { CreditNotes(it.arguments[0] as Document) }
    }

    @Test
    fun `previa de vinculo puro aceita valor exato e avisa diferenca dentro da tolerancia`() {
        contrato()
        whenever(classificacao.classificar(1)).thenReturn(emptyList())
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot(7, "999.95"), snapshot(8, "1000.01"), snapshot(9, "1000.00")))
        odpi(7, "999.95"); odpi(9, "1000.00")
        val previa = service().previa(1, emptyList())
        assertEquals(0, previa.saldoNecessario.compareTo(BigDecimal("1000.00")))
        val porEntry = previa.candidatos.associateBy { it.docEntry }
        assertTrue(porEntry[9]!!.elegivel)
        assertTrue(porEntry[7]!!.elegivel)
        assertNotNull(porEntry[7]!!.aviso)
        assertFalse(porEntry[8]!!.elegivel)
        assertTrue(porEntry[8]!!.motivos.single().contains("Solicite ao financeiro o cancelamento"))
        verify(downPayments, never()).getById(8)
    }

    @Test
    fun `so o adiantamento pago, nao devolvido e nao usado em nota orienta a reaproveitar o pagamento`() {
        contrato()
        whenever(classificacao.classificar(1)).thenReturn(listOf())
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot(7, "1500.00"), snapshot(8, "1500.00", pago = "0"),
            snapshot(9, "400.00").copy(devolvido = true), snapshot(10, "400.00", pago = "399.00"),
            snapshot(11, "1500.00").copy(apropriado = BigDecimal("1500.00"))))

        val motivos = service().previa(1, emptyList()).candidatos.associate { c -> c.docEntry to c.motivos.single { "que o necessário" in it } }

        assertEquals("O valor (R$ 1.500,00) é R$ 500,00 maior que o necessário. Solicite ao financeiro o cancelamento desse " +
            "adiantamento para reaproveitar o pagamento neste contrato.", motivos[7])
        assertEquals("O valor (R$ 1.500,00) é R$ 500,00 maior que o necessário.", motivos[8])
        assertEquals("O valor (R$ 400,00) é R$ 600,00 menor que o necessário.", motivos[9])
        assertEquals("O valor (R$ 400,00) é R$ 600,00 menor que o necessário.", motivos[10])
        assertEquals("O valor (R$ 1.500,00) é R$ 500,00 maior que o necessário.", motivos[11])
    }

    @Test
    fun `substituicao grava vinculo, desvinculo, devolucao e auditoria num changeset`() {
        cenarioSubstituicao()
        val docs = service().executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("1000.00")), solicitante)
        val lote = argumentCaptor<BatchList>()
        verify(batch).run(lote.capture())
        val itens = lote.firstValue.toList()
        assertEquals(listOf(BatchMethod.PATCH, BatchMethod.PATCH, BatchMethod.POST, BatchMethod.POST), itens.map { it.method })
        assertTrue(itens[1].payload is DownPaymentUnsetVendaFutura)
        assertTrue(itens[2].payload is CreditNotes)
        assertEquals("SUBSTITUICAO", (itens[3].payload as VinculoAdiantamentoLog).U_Tipo)
        assertTrue((itens[3].payload as VinculoAdiantamentoLog).Code.matches(Regex("VA1-7-\\d{15}")))
        assertEquals(7, docs.first().docEntry)
    }

    @Test
    fun `substituicao vai para o historico depois do changeset e o reprocessamento repete o mesmo Code`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        cenarioSubstituicao()
        service().also { it.historico = historico.service }
            .executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("1000.00")), solicitante)
        val linha = historico.linhas().single()
        assertEquals("ADIANTAMENTO_SUBSTITUIDO", linha.U_Tipo)
        assertEquals("ADIANTAMENTO_SUBSTITUIDO-ODPI-7-C1", linha.Code)
        assertEquals(1, linha.U_Contrato)
        assertTrue(linha.U_Detalhe!!.contains("3"), linha.U_Detalhe)
    }

    @Test
    fun `vinculo ja concluido registra de novo com o mesmo Code (o SAP descarta a repetida)`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        contrato()
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot(7, "1000.00", contrato = 1)))
        service().also { it.historico = historico.service }
            .executar(1, PedidoVinculoAdiantamento(7, listOf(), BigDecimal("1000.00")), solicitante)
        assertEquals(listOf("ADIANTAMENTO_VINCULADO-ODPI-7-C1"), historico.linhas().map { it.Code })
    }

    @Test
    fun `changeset recusado nao vai para o historico`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        cenarioSubstituicao()
        whenever(batch.run(any<BatchList>())).thenThrow(RuntimeException("SAP recusou"))
        assertThrows<RuntimeException> {
            service().also { it.historico = historico.service }
                .executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("1000.00")), solicitante)
        }
        assertTrue(historico.linhas().isEmpty())
    }

    @Test
    fun `valor conferido diferente do saldo atual pede nova previa e nao grava`() {
        cenarioSubstituicao()
        val e = assertThrows<IllegalStateException> {
            service().executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("999.00")), solicitante)
        }
        assertTrue(e.message!!.contains("atualize a prévia"))
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `reprocessamento de operacao ja concluida nao grava de novo`() {
        contrato()
        whenever(candidatos.consultar(1)).thenReturn(listOf(
            snapshot(3, "1000.00", contrato = null, pago = "0").copy(devolvido = true),
            snapshot(7, "1000.00", contrato = 1)))
        val docs = service().executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("1000.00")), solicitante)
        verify(batch, never()).run(any<BatchList>())
        assertEquals("ADIANTAMENTO_VINCULADO", docs.first().tipo)
    }

    @Test
    fun `antigo com boleto ativo, ou banco fora do ar nao pode ser substituido, com pix valido pode`() {
        cenarioSubstituicao()
        whenever(boletos.consultar(3, 1)).thenReturn(listOf(StatusBoletoAdiantamento("123", "Confirmado")))
        val ativo = service().previa(1, listOf(3))
        assertFalse(ativo.adiantamentos.single().substituivel)
        assertTrue(ativo.adiantamentos.single().motivos.any { it.contains("Boleto ativo no banco (Confirmado") })
        assertTrue(ativo.erros.isNotEmpty())

        whenever(boletos.consultar(3, 1)).thenThrow(RuntimeException("odbc"))
        assertFalse(service().previa(1, listOf(3)).adiantamentos.single().substituivel)

        doReturn(emptyList<StatusBoletoAdiantamento>()).whenever(boletos).consultar(3, 1)
        odpi(3, "1000.00", contrato = 1, pix = ",\"U_pix_reference\":\"abc\",\"U_pix_consultar_ate\":\"2999-01-01T00:00:00-03:00\"")
        val pix = service().previa(1, listOf(3))
        val comPix = pix.adiantamentos.single()
        assertTrue(comPix.substituivel && comPix.aviso!!.startsWith("O PIX do adiantamento Nº"), comPix.toString())
    }

    @Test
    fun `tipo ausente sem lancamento contabil bloqueia e com lancamento passa`() {
        contrato()
        whenever(classificacao.classificar(1)).thenReturn(emptyList())
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot(7, "1000.00", lancamento = false), snapshot(8, "1000.00")))
        odpi(7, "1000.00", tipo = null); odpi(8, "1000.00", tipo = null)
        val porEntry = service().previa(1, emptyList()).candidatos.associateBy { it.docEntry }
        assertFalse(porEntry[7]!!.elegivel)
        assertTrue(porEntry[8]!!.elegivel)
        assertFalse(service(fallback = false).previa(1, emptyList()).candidatos.first { it.docEntry == 8 }.elegivel)
    }

    @Test
    fun `contrato concluido bloqueia`() {
        contrato(Status.concluido)
        whenever(classificacao.classificar(1)).thenReturn(emptyList())
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot(7, "1000.00")))
        odpi(7, "1000.00")
        val previa = service().previa(1, emptyList())
        assertTrue(previa.erros.isNotEmpty())
        assertFalse(previa.candidatos.single().elegivel)
    }

    @Test
    fun `adiantamento em outra conta e recusado com as duas contas na mensagem`() {
        contrato()
        whenever(classificacao.classificar(1)).thenReturn(emptyList())
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot(7, "1000.00").copy(contaControle = "1.1.2.004.00001")))
        assertEquals(listOf("Lançado na conta 1.1.2.004.00001, e a conta do cliente é 1.1.2.001.00001. Procure o financeiro."),
            service().previa(1, emptyList()).candidatos.single().motivos)
    }

    @Test
    fun `tolerancia acima do spread maximo e recusada no boot`() {
        assertThrows<IllegalArgumentException> {
            VinculoAdiantamentoService(contratos, classificacao, candidatos, boletos, downPayments, creditNotes, factory, logs,
                batch, sql, trava, ConferenciaPixAdiantamento(pixBanco), BigDecimal("1.50"), BigDecimal("1.00"), true)
        }
    }

    @Test
    fun `substituicao confere no banco o PIX expirado do antigo - pago e baixado e nada e devolvido`() {
        cenarioSubstituicao()
        odpi(3, "1000.00", contrato = 1, pix = ",\"U_pix_reference\":\"abc\",\"U_pix_consultar_ate\":\"2000-01-01T00:00:00-03:00\"")
        whenever(pixBanco.verificaPixEhBaixa(any<Document>(), any())).thenReturn(Transaction("abc").also { it.paid = true })
        val e = assertThrows<IllegalStateException> {
            service().executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("1000.00")), solicitante)
        }
        assertTrue(e.message!!.contains("foi pago"))
        verify(batch, never()).run(any<BatchList>())

        whenever(pixBanco.verificaPixEhBaixa(any<Document>(), any())).thenThrow(RuntimeException("uzzipay"))
        assertThrows<IllegalStateException> {
            service().executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("1000.00")), solicitante)
        }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `dois contratos disputando o mesmo adiantamento novo - o segundo e recusado pela trava do adiantamento`() {
        cenarioSubstituicao()
        val outroContrato = mutableListOf<Exception>()
        val snapshots = candidatos.consultar(1)
        whenever(candidatos.consultar(1)).thenAnswer {
            // contract 2 tries the same new advance while contract 1 holds it
            outroContrato += assertThrows<ContratoOcupadoException> {
                service().executar(2, PedidoVinculoAdiantamento(7, emptyList(), BigDecimal("1000.00")), solicitante)
            }
            snapshots
        }
        service().executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("1000.00")), solicitante)
        assertEquals(1, outroContrato.size)
        verify(batch).run(any<BatchList>())
        verify(candidatos, never()).consultar(2)
    }

    @Test
    fun `adiantamento novo vinculado por fora antes do changeset nao e gravado`() {
        cenarioSubstituicao()
        whenever(downPayments.getById(7)).thenReturn(odpiOData(7, "1000.00"), odpiOData(7, "1000.00", contrato = 2))
        val e = assertThrows<IllegalStateException> {
            service().executar(1, PedidoVinculoAdiantamento(7, listOf(3), BigDecimal("1000.00")), solicitante)
        }
        assertTrue(e.message!!.contains("contrato 2"))
        verify(batch, never()).run(any<BatchList>())
    }
}
