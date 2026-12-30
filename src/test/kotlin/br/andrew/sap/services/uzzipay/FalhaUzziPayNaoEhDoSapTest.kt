package br.andrew.sap.services.uzzipay

import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.CandidatosVinculoAdiantamentoService
import br.andrew.sap.services.comercial.ConferenciaPixAdiantamento
import br.andrew.sap.services.comercial.DevolucaoAdiantamentoService
import br.andrew.sap.services.comercial.SnapshotCandidatoVinculo
import br.andrew.sap.services.comercial.StatusBoletoAdiantamento
import br.andrew.sap.services.comercial.StatusBoletoAdiantamentoService
import br.andrew.sap.services.comercial.operacao.AndamentoOperacao
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.comercial.operacao.ErroComCodigo
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.AccountsReceivableService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import br.andrew.sap.services.security.liberacao.Solicitante
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.mock.http.client.MockClientHttpResponse
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * Falha da UzziPay não é falha do SAP: antes da gravação, nada foi gravado. Se [UzziPayHttpException] voltar a levar a exceção
 * original como causa, um tempo esgotado na UzziPay passa a contar como resultado incerto do SAP e estes testes falham.
 */
class FalhaUzziPayNaoEhDoSapTest {
    private val downPayments = mock<DownPaymentService>()
    private val candidatos = mock<CandidatosVinculoAdiantamentoService>()
    private val boletos = mock<StatusBoletoAdiantamentoService>()
    private val batch = mock<BatchService>()
    private val sql = mock<SqlQueriesService>()
    private val recebimentos = mock<AccountsReceivableService>()
    private val odbc = mock<OdbcClient>()
    private var falha = ""
    private var pago = false
    private val rest = RestTemplate().also { r -> r.interceptors.add(ClientHttpRequestInterceptor { req, _, _ ->
        val token = req.uri.path.contains("token")
        fun json(s: HttpStatus, b: String) = MockClientHttpResponse(b.toByteArray(), s).also { it.headers.contentType = MediaType.APPLICATION_JSON }
        when {
            token && falha == "token401" -> json(HttpStatus.UNAUTHORIZED, "{}")
            token -> json(HttpStatus.OK, """{"access_token":"t"}""")
            falha == "timeout" -> throw SocketTimeoutException("read timed out")
            falha == "connect" -> throw ConnectException("refused")
            falha == "502" -> json(HttpStatus.BAD_GATEWAY, "x")
            falha == "403" -> json(HttpStatus.FORBIDDEN, "{}")
            falha == "vazio" -> json(HttpStatus.OK, "{}")
            falha == "semPaid" -> json(HttpStatus.OK, """{"txId":"ref"}""")
            else -> json(HttpStatus.OK, """{"txId":"ref","paid":$pago,"receivedAmount":500.0}""")
        }
    }) }
    private val ambiente = UzziPayEnvrioment().apply {
        host = "https://pix.example.invalid"; authUrl = "https://oauth.example.invalid/token"; authGrantType = "client_credentials"
        contas = listOf(ContaUzziPayPix().apply { idFilial = 1; cnpj = "12345678000190"; chavePix = "x"; privateKey = "k" })
    }
    private val config = mock<RestTemplateConfig>().also { whenever(it.uzziPayRestTemplate()).thenReturn(rest) }
    private val pix = PixPaymentVerificationService(TransactionsPixService(config, mock(), UzziPayAuthService(config, ambiente), ambiente),
        recebimentos, odbc, travaLocal())
    private val conferencia = ConferenciaPixAdiantamento(pix)
    private val devolucao = DevolucaoAdiantamentoService(downPayments, candidatos, boletos, conferencia, mock(), mock(), batch, sql, travaLocal())
    private val solicitante = Solicitante("7", "F")

    private fun snapshot(e: Int) = SnapshotCandidatoVinculo(e, e, "2026-12-01", "C1", 1, BigDecimal("500.00"),
        BigDecimal.ZERO, BigDecimal.ZERO, false, true, "CONTA", 1, false, BigDecimal.ZERO, 1, 1, 0, BigDecimal.ZERO, 0, 0, false)

    private fun cenario() {
        listOf(3, 4).forEach { e ->
            whenever(downPayments.getById(e)).thenReturn(OData(linkedMapOf("value" to
                """{"U_venda_futura":1,"DocEntry":$e,"DocNum":"$e","DocTotal":"500.00","CardCode":"C1","BPL_IDAssignedToInvoice":"1","DocumentStatus":"bost_Open",
                   "DocumentLines":[],"DocumentInstallments":[{"InstallmentId":1,"Total":500.0,"U_pix_reference":"ref"}]}""")))
            whenever(boletos.consultar(e, 1)).thenReturn(listOf(StatusBoletoAdiantamento("1", "Cancelado")))
        }
        whenever(sql.execute(eq("devolucao-adiantamento.sql"), any<Parameter>())).thenReturn(null)
        whenever(candidatos.consultar(1)).thenReturn(listOf(snapshot(3), snapshot(4)))
        whenever(downPayments.devolucaoAdiantamentoVendaFutura(any())).thenAnswer { CreditNotes(it.arguments[0] as Document) }
        whenever(odbc.consultar(any(), any(), any())).thenAnswer {
            if ((it.getArgument<Map<String, Any?>>(1)).containsKey("adiantamento") ) QueryResponse(rows = listOf(mapOf("Parcela" to 1, "Saldo" to "500")))
            else QueryResponse(rows = listOf())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["timeout", "connect", "502", "403", "token401", "vazio", "semPaid"])
    fun `falha da UzziPay antes da devolucao e nada gravado e nao vale como PIX sem pagamento`(f: String) {
        cenario(); falha = f
        val andamento = AndamentoOperacao()
        val e = assertThrows<Exception> { andamento.gravar { devolucao.executar(1, 3, solicitante) } }
        val r = andamento.falha(e, "x")
        assertEquals("NADA_GRAVADO", (r as ErroComCodigo).codigo)
        assertFalse(r is SapIndisponivelException)
        assertFalse(LiberacaoContratoService.resultadoIncerto(e))
        verify(batch, never()).run(any<BatchList>())
        verifyNoInteractions(recebimentos)
        val dp = downPayments.getById(3).tryGetValue<DownPayment>()
        assertThrows<Exception> { conferencia.conferirSubstituicao(dp, dp.documentInstallments!!) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["timeout", "connect", "502"])
    fun `falha da UzziPay depois da primeira devolucao gravada e gravado parcial`(f: String) {
        cenario()
        val andamento = AndamentoOperacao()
        andamento.gravar { devolucao.executar(1, 3, solicitante) }
        andamento.documentos += DocumentoGerado("DEVOLUCAO", 103, null)
        falha = f
        val e = assertThrows<Exception> { andamento.gravar { devolucao.executar(1, 4, solicitante) } }
        assertEquals("GRAVADO_PARCIAL", (andamento.falha(e, "x") as ErroComCodigo).codigo)
        verify(batch, times(1)).run(any<BatchList>())
    }

    @Test
    fun `timeout do SAP continua incerto na baixa do PIX pago e no lote`() {
        cenario()
        val sap = ResourceAccessException("I/O", SocketTimeoutException("sap"))
        doThrow(sap).whenever(batch).run(any<BatchList>())
        val a = AndamentoOperacao()
        val e = assertThrows<Exception> { a.gravar { devolucao.executar(1, 3, solicitante) } }
        assertEquals("RESULTADO_INCERTO", (a.falha(e, "x") as ErroComCodigo).codigo)

        pago = true
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { i ->
            val p = i.getArgument<Map<String, Any?>>(1)
            if (p.containsKey("adiantamento") && i.getArgument<Int>(2) == 1000) QueryResponse(rows = listOf(mapOf("Parcela" to 1, "Saldo" to "500")))
            else QueryResponse(rows = listOf())
        }
        doThrow(sap).whenever(recebimentos).baixaPixBy(any(), any(), any(), any(), anyOrNull())
        val b = AndamentoOperacao()
        val e2 = assertThrows<Exception> { b.gravar { devolucao.executar(1, 3, solicitante) } }
        verify(recebimentos).baixaPixBy(any(), any(), any(), any(), anyOrNull())
        assertEquals("RESULTADO_INCERTO", (b.falha(e2, "x") as ErroComCodigo).codigo)
        assertTrue(LiberacaoContratoService.resultadoIncerto(e2))
        verify(batch, times(1)).run(any<BatchList>())
    }
}
