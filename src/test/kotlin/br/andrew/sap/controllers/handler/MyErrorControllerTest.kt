package br.andrew.sap.controllers.handler

import br.andrew.sap.controllers.comercial.LeituraContratoVendaFutura
import br.andrew.sap.controllers.documents.DownPaymentController
import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.comercial.PixRequestAdiantamento
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.self.vendafutura.BoletoVf
import br.andrew.sap.model.telegram.TipoMensagem
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.model.uzzipay.Payer
import br.andrew.sap.model.uzzipay.RequestPixDueDate
import br.andrew.sap.model.uzzipay.builder.RequestPixDueDateSemContaBuilder
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.comercial.ConferenciaPixAdiantamento
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.TransactionsPixService
import br.andrew.sap.services.uzzipay.UzziPayAuthService
import br.andrew.sap.services.uzzipay.UzziPayTokenException
import brave.Tracer
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withException
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.time.LocalDate

class MyErrorControllerTest {
    private val telegram = mock<TelegramRequestService>()
    private val tracer = mock<Tracer>(defaultAnswer = RETURNS_DEEP_STUBS).also {
        whenever(it.currentSpan().context().spanIdString()).thenReturn("trace-teste")
    }
    private val config = RestTemplateConfig()
    private val rest = config.uzziPayRestTemplate()
    private val upstream = MockRestServiceServer.bindTo(rest).build()
    private val checkout = mock<DownPaymentService>()
    private val events = mock<ApplicationEventPublisher>()
    private val contractLock = travaLocal()
    private val controller = DownPaymentController(checkout, 0.0).apply {
        leitura = mock<LeituraContratoVendaFutura>()
        travaContrato = contractLock
    }
    private val mvc = MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(ControllerAdviceExceptionHandler(tracer, telegram, events))
        .build()

    @AfterEach
    fun limparContas() {
        RequestPixDueDateSemContaBuilder.clearContasConfiguradas()
        PixRequestAdiantamento.clearContasConfiguradas()
    }

    @ParameterizedTest
    @EnumSource(value = HttpStatus::class, names = ["UNAUTHORIZED", "FORBIDDEN"])
    fun `recusa OAuth retorna 503 e libera a trava sem expor credenciais`(status: HttpStatus) {
        upstream.expect(requestTo(TOKEN_URL)).andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON)
            .body("""{"error":"unauthorized_client","error_description":"$CLIENT_ID $SECRET $TOKEN $TOKEN_URL"}"""))
        prepararPix()

        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val restLogger = LoggerFactory.getLogger(RestTemplate::class.java) as Logger
        val previousLevel = restLogger.level
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        root.addAppender(appender)
        restLogger.level = Level.DEBUG
        try {
            val response = chamarPix(503, "A UzziPay recusou o acesso do portal. A geração de PIX foi interrompida. Avise a Tecnologia.")
            val logs = appender.list.joinToString { it.formattedMessage + it.throwableProxy?.message.orEmpty() }
            listOf(CLIENT_ID, SECRET, TOKEN, TOKEN_URL, "unauthorized_client").forEach {
                assertFalse(it in response, "resposta contém dado do OAuth")
            }
            listOf(CLIENT_ID, SECRET, TOKEN, TOKEN_URL, "unauthorized_client").forEach {
                assertFalse(it in logs, "log contém dado do OAuth")
            }
            verifyNoInteractions(telegram)
        } finally {
            restLogger.level = previousLevel
            root.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `troca OAuth nao escreve endereco nem corpo no log do RestTemplate e do Apache`() {
        val body = """{"error":"unauthorized_client","client_id":"$CLIENT_ID","client_secret":"$SECRET","token":"$TOKEN"}"""
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") {
            it.requestBody.readAllBytes()
            it.responseHeaders.add("Content-Type", "application/json")
            it.sendResponseHeaders(401, body.length.toLong())
            it.responseBody.use { out -> out.write(body.toByteArray()) }
        }
        server.start()
        val url = "http://${server.address.hostString}:${server.address.port}/auth/token"
        val loggers = listOf("org.apache.hc", "org.springframework.web.client").map { LoggerFactory.getLogger(it) as Logger }
        val levels = loggers.map { it.level }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        root.addAppender(appender)
        loggers.forEach { it.level = Level.DEBUG }
        fun logs() = appender.list.joinToString("\n") { it.formattedMessage + it.throwableProxy?.message.orEmpty() }
        val sensiveis = listOf(url, "/auth/token", CLIENT_ID, SECRET, TOKEN, "unauthorized_client")
        try {
            // controle: fora do cliente da UzziPay, a mesma chamada escreve tudo
            assertThrows<HttpClientErrorException> { config.uzziPayRestTemplate().postForEntity(url, null, String::class.java) }
            sensiveis.forEach { assertTrue(it in logs(), "o controle deveria registrar $it") }
            appender.list.clear()

            val ambiente = ambienteUzziPay().apply { authUrl = url }
            val erro = assertThrows<UzziPayTokenException> { UzziPayAuthService(config, ambiente).getToken() }

            assertEquals(401, erro.status?.value())
            sensiveis.forEach { assertFalse(it in logs(), "log contém dado do OAuth") }
            assertTrue("HTTP 401" in logs())
        } finally {
            loggers.zip(levels).forEach { (logger, level) -> logger.level = level }
            root.detachAppender(appender)
            appender.stop()
            server.stop(0)
        }
    }

    @ParameterizedTest
    @EnumSource(value = HttpStatus::class, names = ["UNAUTHORIZED", "FORBIDDEN"])
    fun `recusa OAuth ao conferir o PIX vencido retorna 503 e nao gera outro`(status: HttpStatus) {
        // so o token e esperado: consultar a transacao ou gerar o QR faria o upstream falhar
        upstream.expect(requestTo(TOKEN_URL)).andRespond(withStatus(status))
        val configMock = mock<RestTemplateConfig>()
        whenever(configMock.uzziPayRestTemplate()).thenReturn(rest)
        val ambiente = ambienteUzziPay().apply {
            contas = listOf(ContaUzziPayPix().apply { idFilial = 3; cnpj = "12345678000190"; chavePix = "pix-teste"; privateKey = "k-teste" })
        }
        val auth = UzziPayAuthService(configMock, ambiente)
        val qrCode = mock<DynamicPixQrCodeService>()
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(mapOf("Parcela" to 1, "Saldo" to "1000"))))
        val parceiros = mock<BusinessPartnersService>()
        whenever(parceiros.getById(any<String>())).thenReturn(OData(linkedMapOf(
            "value" to """{"CardCode":"C-001","CardName":"Cliente","BPFiscalTaxIDCollection":[{"TaxId4":"12345678901"}]}""")))
        val service = DownPaymentService(mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), qrCode, parceiros,
            "VF-ITEM", 66, "none", mock(), mock()).also {
            it.odbc = odbc
            it.camposPix = mock()
            it.conferenciaPix = ConferenciaPixAdiantamento(PixPaymentVerificationService(
                TransactionsPixService(configMock, mock(), auth, ambiente), mock(), odbc, mock()))
        }
        val parcela = Installment(LocalDate.now().minusDays(3), 1000.0).apply {
            InstallmentId = 1
            U_pix_reference = "ref-vencida"
            U_pix_due_date = LocalDate.now().minusDays(2).toString()
        }
        val adiantamento = DownPayment("C-001", "2026-07-16", listOf(Product("VF-ITEM", "1", "1000.00", 66)), "3").apply {
            docEntry = 321
            docNum = "654"
            docObjectCode = DocumentTypes.oDownPayments
            documentInstallments = listOf(parcela)
        }
        whenever(checkout.createPixByContratoVendaFutura(10, 0.0)).thenAnswer {
            service.createPix(adiantamento)
            emptyList<BoletoVf>()
        }

        chamarPix(503, "A UzziPay recusou o acesso do portal. Não foi possível confirmar o pagamento do PIX anterior. " +
            "A geração de PIX foi interrompida. Avise a Tecnologia.")

        verifyNoInteractions(qrCode)
        assertEquals("ref-vencida", parcela.U_pix_reference)
    }

    @Test
    fun `recusa no QR protege resposta log Telegram e evento de erro`() {
        val qrUrl = "$PIX_HOST/gateway/v1/qr-codes/dynamic/due-date"
        val body = "<html>bearer-refletido Bearer $TOKEN em $qrUrl</html>"
        upstream.expect(requestTo(TOKEN_URL)).andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
            .body("""{"access_token":"$TOKEN"}"""))
        upstream.expect(requestTo(qrUrl)).andExpect(header("Authorization", "Bearer $TOKEN"))
            .andRespond(withStatus(HttpStatus.FORBIDDEN).contentType(MediaType.TEXT_HTML).body(body))
        prepararPix(comParcelaReal = true)

        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        root.addAppender(appender)
        try {
            val message = "Falha de comunicação com a uzzipay"
            val response = chamarPix(500, message)
            val event = argumentCaptor<Throwable>()
            verify(events).publishEvent(event.capture())
            verify(telegram).send(message, TipoMensagem.erros)
            val logs = appender.list.joinToString { it.formattedMessage + it.throwableProxy?.message.orEmpty() }
            listOf(TOKEN, qrUrl, body, "bearer-refletido").forEach {
                assertFalse(it in response)
                assertFalse(it in logs)
                assertFalse(it in event.firstValue.stackTraceToString())
            }
        } finally {
            root.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `falha 5xx no token retorna 503 com orientacao para tentar novamente`() {
        upstream.expect(requestTo(TOKEN_URL)).andRespond(withStatus(HttpStatus.BAD_GATEWAY))
        prepararPix()

        chamarPix(503, INDISPONIVEL)
    }

    @Test
    fun `timeout no token retorna 503 com orientacao para tentar novamente`() {
        upstream.expect(requestTo(TOKEN_URL)).andRespond(withException(SocketTimeoutException("timeout em $TOKEN_URL")))
        prepararPix()

        chamarPix(503, INDISPONIVEL)
    }

    @Test
    fun `erro HTTP com HTML retorna a mensagem generica`() {
        upstream.expect(requestTo(OTHER_URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST)
            .contentType(MediaType.TEXT_HTML).body("<html>$SECRET</html>"))
        simularFalhaHttp()
        val logger = LoggerFactory.getLogger(MyErrorController::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            assertFalse(SECRET in chamarPix(500, "Erro inesperado"))

            val log = appender.list.single()
            assertTrue("HTTP 400" in log.formattedMessage && "trace-teste" in log.formattedMessage)
            val pilha = ThrowableProxyUtil.asString(log.throwableProxy)
            assertTrue("HttpClientErrorException" in pilha && MyErrorControllerTest::class.java.name in pilha, pilha)
            assertFalse(SECRET in log.formattedMessage + pilha)
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `erro HTTP com corpo vazio retorna a mensagem generica`() {
        upstream.expect(requestTo(OTHER_URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST))
        simularFalhaHttp()

        chamarPix(500, "Erro inesperado")
    }

    @Test
    fun `erro HTTP com corpo JSON de outro serviço retorna a mensagem generica`() {
        upstream.expect(requestTo(OTHER_URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED)
            .contentType(MediaType.APPLICATION_JSON).body("""{"error":"unauthorized_client","detail":"$SECRET"}"""))
        simularFalhaHttp()

        assertFalse(SECRET in chamarPix(500, "Erro inesperado"))
    }

    @Test
    fun `erro HTTP do SAP mantém a mensagem original`() {
        upstream.expect(requestTo(OTHER_URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST)
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"error":{"code":-5002,"message":{"lang":"pt-br","value":"Regra do SAP"}}}"""))
        simularFalhaHttp()

        chamarPix(500, "Regra do SAP")
    }

    private fun simularFalhaHttp() {
        whenever(checkout.createPixByContratoVendaFutura(10, 0.0)).thenAnswer {
            rest.getForEntity(OTHER_URL, String::class.java)
            emptyList<BoletoVf>()
        }
    }

    private fun prepararPix(comParcelaReal: Boolean = false) {
        val configMock = mock<RestTemplateConfig>()
        whenever(configMock.uzziPayRestTemplate()).thenReturn(rest)
        val ambiente = ambienteUzziPay()
        val pix = DynamicPixQrCodeService(rest, ambiente, UzziPayAuthService(configMock, ambiente))
        val parcela = if (comParcelaReal) {
            val conta = ContaUzziPayPix().apply { cnpj = "12345678000190"; chavePix = "pix-teste"; privateKey = "k-teste" }
            ambiente.contas = listOf(conta)
            RequestPixDueDate("Num1-Entry2-ins:1-oDownPayments-1", conta, BigDecimal.TEN, LocalDate.now().plusDays(1),
                Payer("12345678901", "Cliente teste", "pix@example.invalid", "Rua Teste", "Porto Velho", "RO", "76800000"),
                "12345678000190")
        } else {
            mock<RequestPixDueDate>().also {
                whenever(it.getContaSelecioanda(emptyList())).thenReturn(mock<ContaUzziPayPix>())
            }
        }
        whenever(checkout.createPixByContratoVendaFutura(10, 0.0)).thenAnswer {
            pix.genereateFor(parcela)
            emptyList<BoletoVf>()
        }
    }

    private fun ambienteUzziPay() = UzziPayEnvrioment().apply {
        host = PIX_HOST
        authUrl = TOKEN_URL
        authGrantType = "client_credentials"
        authClientId = CLIENT_ID
        authClientSecret = SECRET
    }

    private fun chamarPix(status: Int, mensagem: String): String {
        val admin = User("1", "Admin teste", UserOriginEnum.EmployeesInfo, "", "", "", listOf(), listOf("admin", "pix_admin"))
        val result = mvc.perform(post("/down-payment/contrato-venda-futura/10/pix").principal(admin))
            .andExpect(jsonPath("$.mensagem").value(mensagem))
            .andExpect(jsonPath("$.traceId").value("trace-teste"))
            .andExpect(jsonPath("$.causeBy").doesNotExist())
            .andExpect(jsonPath("$.stackTrace").doesNotExist())
            .andReturn().response
        assertEquals(status, result.status)
        assertFalse(contractLock.ocupado(10))
        upstream.verify()
        return result.getContentAsString(Charsets.UTF_8)
    }

    private companion object {
        const val TOKEN_URL = "https://oauth.example.invalid/auth/token"
        const val PIX_HOST = "https://pix.example.invalid"
        const val OTHER_URL = "https://upstream.example.invalid/resource"
        const val CLIENT_ID = "client-id-de-teste"
        const val SECRET = "segredo-de-teste"
        const val TOKEN = "token-de-teste"
        const val INDISPONIVEL = "A UzziPay está indisponível. A geração de PIX foi interrompida. Tente novamente em instantes."
    }
}
