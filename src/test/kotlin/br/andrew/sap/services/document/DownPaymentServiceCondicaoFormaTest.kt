package br.andrew.sap.services.document

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.bank.IncomingPaymentService
import br.andrew.sap.services.bank.PaymentTermsTypesService
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.comercial.operacao.AndamentoOperacao
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.infrastructure.odata.Parameter
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.spy
import org.mockito.kotlin.whenever
import org.mockito.kotlin.verify
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.argThat
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.assertDoesNotThrow
import br.andrew.sap.model.enums.Cancelled
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.time.LocalDate
import br.andrew.sap.model.exceptions.NotFoundException
import br.andrew.sap.model.sap.sistema.ErrorMsg
import br.andrew.sap.model.sap.sistema.SapError
import br.andrew.sap.model.sap.sistema.SapMessage
import tools.jackson.core.JacksonException
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import br.andrew.sap.model.sap.sistema.Session
import org.junit.jupiter.api.Assertions.assertFalse
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess

/**
 * O adiantamento (boleto) do contrato sai com a condicao e a forma do pedido de origem - as mesmas
 * da minuta. Antes o SAP preenchia com as do cadastro do cliente (contrato 713: pedido "60" na
 * conta 1199, boleto "150" na conta 126455).
 */
class DownPaymentServiceCondicaoFormaTest {

    private val orderService = mock(OrdersService::class.java)
    private val sql = mock(SqlQueriesService::class.java)
    private val bankPlus = mock(BankPlusService::class.java)
    private val service = novoService("FORMA-CONFIG")

    private fun novoService(formaConfig: String, boletoAutomatico: Boolean = false) = spy(DownPaymentService(
        mock(SapEnvrioment::class.java),
        sql,
        orderService,
        mock(PaymentTermsTypesService::class.java),
        bankPlus,
        mock(IncomingPaymentService::class.java),
        mock(CreditNotesService::class.java),
        mock(BatchService::class.java),
        mock(JournalEntriesService::class.java),
        mock(DynamicPixQrCodeService::class.java),
        mock(BusinessPartnersService::class.java),
        "VF-ITEM",
        66,
        formaConfig,
        mock(RestTemplate::class.java),
        mock(AuthService::class.java),
        boletoAutomatico = boletoAutomatico,
    ))

    private val contrato = Contrato(99, "C0001", mutableListOf(Item("A", "A", 10.0, 1.0, 10.0, 0.0, 1.0, "UN")), 1, "Cliente", 2)
        .also { it.DocEntry = 713 }
    private val parcela = PaymentDueDates(BigDecimal("100.00"), LocalDate.of(2027, 1, 16))

    private fun pedido(condicao: Int?, forma: String?) =
        OrderSales("C0001", "2026-11-16", listOf()).also { it.paymentGroupCode = condicao; it.paymentMethod = forma }

    @Test
    fun `usa condicao e forma do pedido`() {
        val adiantamento = service.adiantamentosVendaFuturaWithoutSave(contrato, parcela, pedido(13, "BB-RC-BOL-1199"))

        assertEquals(13, adiantamento.paymentGroupCode)
        assertEquals("BB-RC-BOL-1199", adiantamento.paymentMethod)
    }

    @Test
    fun `pedido sem forma cai na forma configurada`() {
        val adiantamento = service.adiantamentosVendaFuturaWithoutSave(contrato, parcela, pedido(13, " "))

        assertEquals("FORMA-CONFIG", adiantamento.paymentMethod)
    }

    @Test
    fun `sem pedido informado busca o pedido do contrato - troca`() {
        val odata = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido(13, "BB-RC-BOL-1199"))))
        whenever(orderService.getById(99)).doReturn(odata)

        val adiantamento = service.adiantamentosVendaFuturaWithoutSave(contrato, parcela)

        assertEquals(13, adiantamento.paymentGroupCode)
        assertEquals("BB-RC-BOL-1199", adiantamento.paymentMethod)
    }

    @Test
    fun `pedido sem condicao usa a do contrato, nao a do cadastro do cliente`() {
        contrato.U_condicaoPagamento = 13

        val adiantamento = service.adiantamentosVendaFuturaWithoutSave(contrato, parcela, pedido(null, "BB-RC-BOL-1199"))

        assertEquals(13, adiantamento.paymentGroupCode)
    }

    @Test
    fun `perda da trava apos criar adiantamento impede emissao bancaria`() {
        val service = novoService("FORMA-CONFIG", boletoAutomatico = true)
        val odata = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido(13, null))))
        whenever(orderService.getById(99)).doReturn(odata)
        val salvo = Document("C0001", "2027-01-16", listOf(), "2").also { it.docEntry = 9 }
        doReturn(salvo).whenever(service).adiantamentosVendaFuturaSave(eq(contrato), any(), any())
        var checagens = 0

        val erro = assertThrows<IllegalStateException> {
            service.createAdiantamentoBycontrato(contrato, BigDecimal("100"), LocalDate.of(2027, 1, 16)) {
                if (++checagens == 2) throw IllegalStateException("trava perdida")
            }
        }
        assertTrue("DocEntry 9" in erro.message!!, erro.message)
        verify(bankPlus, never()).geraBoletos(any(), any(), any(), any(), any())
    }

    @Test
    fun `falha do BankPlus depois de criar o adiantamento volta como aviso`() {
        val service = novoService("FORMA-CONFIG", boletoAutomatico = true)
        val odata = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido(13, null))))
        whenever(orderService.getById(99)).doReturn(odata)
        val salvo = Document("C0001", "2027-01-16", listOf(), "2").also { it.docEntry = 9; it.docNum = "90" }
        doReturn(salvo).whenever(service).adiantamentosVendaFuturaSave(eq(contrato), any(), any())
        whenever(bankPlus.geraBoletos(any(), any(), any(), any(), any())).thenThrow(RuntimeException("data invalida"))

        val avisos = service.createAdiantamentoBycontrato(contrato, BigDecimal("100"), LocalDate.of(2027, 1, 16)) { }

        assertEquals(1, avisos.size)
        assertTrue(avisos.single().contains("Nº 90") && avisos.single().contains("data invalida"), avisos.single())
    }

    @Test
    fun `vencimento pela condicao tem um dia a mais que o prazo, contado da data pedida`() {
        contrato.U_condicaoPagamento = 21
        assertEquals(listOf(LocalDate.of(2027, 1, 17)),
            service.vencimentosPelaCondicao(contrato, BigDecimal("100"), LocalDate.of(2027, 1, 16)).map { it.dueDate })
    }

    @Test
    fun `parcela seguinte que falha leva junto o aviso do boleto que faltou na anterior`() {
        val service = novoService("FORMA-CONFIG", boletoAutomatico = true)
        val odata = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido(13, null))))
        whenever(orderService.getById(99)).doReturn(odata)
        val salvo = Document("C0001", "2027-01-16", listOf(), "2").also { it.docEntry = 9; it.docNum = "90" }
        doReturn(salvo).doThrow(RuntimeException("SL fora")).whenever(service).adiantamentosVendaFuturaSave(eq(contrato), any(), any())
        whenever(bankPlus.geraBoletos(any(), any(), any(), any(), any())).thenThrow(RuntimeException("data invalida"))
        doReturn(listOf(PaymentDueDates(BigDecimal("50"), LocalDate.of(2027, 1, 16)), PaymentDueDates(BigDecimal("50"), LocalDate.of(2027, 2, 16))))
            .whenever(service).parcelasEmissao(any(), any(), anyOrNull(), anyOrNull())

        val e = assertThrows<RuntimeException> {
            service.createAdiantamentoBycontrato(contrato, BigDecimal("100"), null) { }
        }
        assertEquals("SL fora", e.message)
        assertTrue(e.suppressed.single().message!!.contains("DocEntry 9"), e.suppressed.single().message)
    }

    @Test
    fun `sem boleto automatico confere a trava antes de cada parcela e preserva o adiantamento salvo`() {
        whenever(orderService.getById(99)).doReturn(odata(OData().mapper.writeValueAsString(pedido(13, null))))
        val salvo = Document("C0001", "2027-01-16", listOf(), "2").also { it.docEntry = 9 }
        doReturn(salvo).whenever(service).adiantamentosVendaFuturaSave(eq(contrato), any(), any())
        val seguinte = PaymentDueDates(parcela.value, parcela.dueDate.plusMonths(1))
        val criados = mutableListOf<Int?>()
        var checagens = 0

        val erro = assertThrows<IllegalStateException> {
            service.createAdiantamentosParcelas(contrato, listOf(parcela, seguinte),
                aoCriar = { criados += it.docEntry },
                verificar = { if (++checagens == 2) throw IllegalStateException("trava perdida") },
                aoFalharBoleto = { org.junit.jupiter.api.Assertions.fail<Unit>("Não houve tentativa de registrar boleto") })
        }

        assertEquals("trava perdida", erro.message)
        assertEquals(listOf<Int?>(9), criados)
        verify(service).adiantamentosVendaFuturaSave(eq(contrato), eq(parcela), any())
        org.mockito.kotlin.verifyNoInteractions(bankPlus)
    }

    @Test
    fun `ultimo boleto ignora o devolvido - estorno de PIX expirado nao desliga do contrato`() {
        fun boleto(entry: Int, vencimento: String) =
            Document("C0001", vencimento, listOf(), "2").also { it.docEntry = entry }
        doReturn(listOf(boleto(2, "2027-03-10T00:00:00Z"), boleto(1, "2027-01-16T00:00:00Z")))
            .whenever(service).getByContratoVendaFutura(eq(713), any())
        val devolvido = OData(linkedMapOf("value" to """[{"DocEntry":900}]"""))
        whenever(sql.execute(eq("devolucao-adiantamento.sql"), any<Parameter>()))
            .thenAnswer { if ((it.arguments[1] as Parameter).value == 2) devolvido else null }

        assertEquals("2027-01-16", service.getLastInstallment(713))
    }

    private fun boleto(entry: Int, vencimento: String, cancelado: Boolean = false) =
        Document("C0001", vencimento, listOf(), "2").also {
            it.docEntry = entry
            it.Cancelled = if (cancelado) Cancelled.tYES else Cancelled.tNO
        }

    private fun stubBoletos(vararg boletos: Document) =
        doReturn(boletos.toList()).whenever(service).getByContratoVendaFutura(eq(713), any())

    private fun stubDevolvidos(vararg entries: Int) {
        val devolvido = OData(linkedMapOf("value" to """[{"DocEntry":900}]"""))
        whenever(sql.execute(eq("devolucao-adiantamento.sql"), any<Parameter>()))
            .thenAnswer { if ((it.arguments[1] as Parameter).value in entries.toList()) devolvido else null }
    }

    @Test
    fun `ultimo boleto ignora o cancelado sem consultar devolucao`() {
        stubBoletos(boleto(3, "2027-05-10T00:00:00Z", cancelado = true), boleto(1, "2027-01-16T00:00:00Z"))
        stubDevolvidos()

        assertEquals("2027-01-16", service.getLastInstallment(713))
        verify(sql, times(0)).execute(eq("devolucao-adiantamento.sql"), argThat<Parameter> { key == "docEntry" && value == 3 })
        verify(sql, times(1)).execute(eq("devolucao-adiantamento.sql"), argThat<Parameter> { key == "docEntry" && value == 1 })
    }

    @Test
    fun `todos cancelados - sem ultimo boleto`() {
        stubBoletos(boleto(3, "2027-05-10T00:00:00Z", cancelado = true), boleto(1, "2027-01-16T00:00:00Z", cancelado = true))
        stubDevolvidos()

        assertNull(service.getLastInstallment(713))
        verify(sql, never()).execute(eq("devolucao-adiantamento.sql"), any<Parameter>())
    }

    @Test
    fun `cancelado, devolvido e valido - usa o valido`() {
        stubBoletos(
            boleto(3, "2027-05-10T00:00:00Z", cancelado = true),
            boleto(2, "2027-03-10T00:00:00Z"),
            boleto(1, "2027-01-16T00:00:00Z"))
        stubDevolvidos(2)

        assertEquals("2027-01-16", service.getLastInstallment(713))
        verify(sql, never()).execute(eq("devolucao-adiantamento.sql"), argThat<Parameter> { key == "docEntry" && value == 3 })
    }

    @Test
    fun `busca ultima parcela valida na segunda pagina`() {
        val first = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(
            (1..20).map { boleto(it, "2027-05-10", cancelado = true) }), "odata.nextLink" to "next"))
        val second = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(boleto(21, "2027-01-16")))))
        doReturn(first).whenever(service).get(any(), any(), any())
        doReturn(second).whenever(service).next(first)
        stubDevolvidos()

        assertEquals("2027-01-16", service.getLastInstallment(713))
        verify(service).next(first)
    }

    @Test
    fun `todas as paginas sem parcela valida`() {
        val first = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(
            (1..20).map { boleto(it, "2027-05-10", cancelado = true) }), "odata.nextLink" to "next"))
        val second = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(boleto(21, "2027-01-16", cancelado = true)))))
        doReturn(first).whenever(service).get(any(), any(), any())
        doReturn(second).whenever(service).next(first)

        assertNull(service.getLastInstallment(713))
        verify(service).next(first)
    }

    @Test
    fun `GET do pedido falha - usa condicao do contrato e forma configurada`() {
        contrato.U_condicaoPagamento = 21
        //4xx do SAP convertido por getById; checked para o Mockito (getById sem @Throws), dai o thenAnswer
        whenever(orderService.getById(99)).thenAnswer { throw NotFoundException(SapError(ErrorMsg("-2028", SapMessage("pt-br", "SAP 404")))) }

        val adiantamento = assertDoesNotThrow { service.adiantamentosVendaFuturaWithoutSave(contrato, parcela) }

        assertEquals(21, adiantamento.paymentGroupCode)
        assertEquals("FORMA-CONFIG", adiantamento.paymentMethod)
    }

    @Test
    fun `GET do pedido falha e forma configurada none - forma nula`() {
        contrato.U_condicaoPagamento = 21
        whenever(orderService.getById(99)).thenThrow(HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR))

        val adiantamento = assertDoesNotThrow { novoService("none").adiantamentosVendaFuturaWithoutSave(contrato, parcela) }

        assertEquals(21, adiantamento.paymentGroupCode)
        assertNull(adiantamento.paymentMethod)
    }

    @Test
    fun `GET do pedido com erro 500 - usa condicao do contrato e forma configurada`() {
        contrato.U_condicaoPagamento = 21
        whenever(orderService.getById(99)).thenThrow(HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR))

        val adiantamento = assertDoesNotThrow { service.adiantamentosVendaFuturaWithoutSave(contrato, parcela) }

        assertEquals(21, adiantamento.paymentGroupCode)
        assertEquals("FORMA-CONFIG", adiantamento.paymentMethod)
    }

    /** O pedido pode ter outra condicao e outra forma: sem resposta nao se emite com as do contrato. */
    @Test
    fun `GET do pedido sem resposta do SAP - para sem emitir, e nao conta como resultado incerto`() {
        listOf(ResourceAccessException("Read timed out", java.net.SocketTimeoutException("Read timed out")),
            ResourceAccessException("recusada", java.net.ConnectException("Connection refused")),
            HttpServerErrorException(HttpStatus.BAD_GATEWAY), HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE),
            HttpServerErrorException(HttpStatus.GATEWAY_TIMEOUT),
            RestClientException("corpo parou no meio", java.net.SocketTimeoutException("Read timed out"))).forEach { falha ->
            org.mockito.kotlin.reset(orderService)
            whenever(orderService.getById(99)).thenThrow(falha)
            contrato.U_condicaoPagamento = 21
            val erros = listOf(
                assertThrows<OperacaoNaoGravadaException> { service.adiantamentosVendaFuturaSave(contrato, parcela) },
                contrato.let { it.U_condicaoPagamento = null
                    assertThrows<OperacaoNaoGravadaException> { service.vencimentosPelaCondicao(it, BigDecimal.TEN, LocalDate.of(2027, 1, 16)) } })
            // a troca trataria o tempo esgotado como gravacao incerta, mas nada foi enviado
            erros.forEach { assertFalse(AndamentoOperacao.respostaPerdida(it), "$falha") }
        }
        verify(service, never()).save(any())
    }

    @Test
    fun `GET do pedido com erro generico propaga - sem fallback`() {
        contrato.U_condicaoPagamento = 21
        val erro = RuntimeException("bug inesperado")
        whenever(orderService.getById(99)).thenThrow(erro)

        val lancado = assertThrows<RuntimeException> { service.adiantamentosVendaFuturaWithoutSave(contrato, parcela) }

        assertSame(erro, lancado)
    }

    @Test
    fun `GET do pedido com resposta malformada propaga - sem fallback`() {
        contrato.U_condicaoPagamento = 21
        whenever(orderService.getById(99)).doReturn(OData(linkedMapOf("value" to "{nao e json")))

        assertThrows<JacksonException> { service.adiantamentosVendaFuturaWithoutSave(contrato, parcela) }
    }

    @Test
    fun `GET do pedido com RestClientException generica propaga - sem fallback`() {
        contrato.U_condicaoPagamento = 21
        //ex.: RestTemplate nao conseguiu extrair o corpo de um 200 - nao e erro HTTP nem I/O
        val erro = RestClientException("could not extract response")
        whenever(orderService.getById(99)).thenThrow(erro)

        val lancado = assertThrows<RestClientException> { service.adiantamentosVendaFuturaWithoutSave(contrato, parcela) }

        assertSame(erro, lancado)
    }

    @Test
    fun `SAP responde 200 com JSON malformado - falha propaga pelo OrdersService real`() {
        contrato.U_condicaoPagamento = 21
        //caminho real: OrdersService.getById -> EntitiesService.exchangeWithValidSession -> RestTemplate.
        //MockRestServiceServer substitui o request factory: nenhuma requisicao sai da JVM.
        val restTemplate = RestTemplate()
        val server = MockRestServiceServer.bindTo(restTemplate).build()
        val auth = mock(AuthService::class.java)
        whenever(auth.executeWithValidSession<Any>(any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[1] as (Session) -> Any).invoke(Session("sess-1", "1000", 30))
        }
        val env = SapEnvrioment("http://sap.test", "user", "password", "companyDB")
        val ordersReal = OrdersService(mock(SqlQueriesService::class.java), env, restTemplate, auth)
        server.expect(requestTo(env.host + ordersReal.path() + "(99)"))
            .andExpect(method(HttpMethod.GET))
            .andRespond(withSuccess("{\"DocEntry\": 99, \"PaymentGroupCode\": ", MediaType.APPLICATION_JSON))
        val serviceReal = DownPaymentService(
            env, sql, ordersReal,
            mock(PaymentTermsTypesService::class.java), mock(BankPlusService::class.java),
            mock(IncomingPaymentService::class.java),
            mock(CreditNotesService::class.java), mock(BatchService::class.java),
            mock(JournalEntriesService::class.java), mock(DynamicPixQrCodeService::class.java),
            mock(BusinessPartnersService::class.java),
            "VF-ITEM", 66, "FORMA-CONFIG", restTemplate, auth)

        val lancado = assertThrows<RestClientException> { serviceReal.adiantamentosVendaFuturaWithoutSave(contrato, parcela) }

        //nao e erro HTTP nem I/O: por isso buscaPedidoOrigem nao cai no fallback
        assertFalse(lancado is RestClientResponseException)
        assertFalse(lancado is ResourceAccessException)
        server.verify()
    }

    @Test
    fun `pedido informado nao busca o pedido no SAP`() {
        whenever(orderService.getById(99)).thenThrow(RuntimeException("nao deveria ser chamado"))

        val adiantamento = service.adiantamentosVendaFuturaWithoutSave(contrato, parcela, pedido(13, "BB-RC-BOL-1199"))

        assertEquals(13, adiantamento.paymentGroupCode)
        assertEquals("BB-RC-BOL-1199", adiantamento.paymentMethod)
        verify(orderService, never()).getById(any<Int>())
        verify(orderService, never()).getById(any<String>())
    }

    private fun odata(json: String) = OData(linkedMapOf("value" to json))

    private fun emitirDuas(aoEncontrar: MutableList<Int?>, criados: MutableList<Int?>, service: DownPaymentService = this.service) {
        whenever(orderService.getById(99)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido(13, null)))))
        service.createAdiantamentosParcelas(contrato, listOf(parcela, PaymentDueDates(BigDecimal("50.00"), LocalDate.of(2027, 2, 16))),
            { criados += it.docEntry }, {}, operacao = "equalizar:713:abc", aoEncontrar = { aoEncontrar += it.docEntry })
    }

    @Test
    fun `parcela ja gravada pela mesma operacao nao e emitida nem ganha outro boleto`() {
        val service = novoService("FORMA-CONFIG", boletoAutomatico = true)
        doReturn(odata("""[{"DocEntry":9,"DocNum":"90","CardCode":"C0001","DocDueDate":"2027-01-16","DocumentLines":[],"BPL_IDAssignedToInvoice":"2"}]"""), odata("[]")).whenever(service).get(any<br.andrew.sap.infrastructure.odata.Filter>())
        doReturn(odata("""{"DocEntry":10,"DocNum":"91","CardCode":"C0001","DocDueDate":"2027-01-16","DocumentLines":[],"BPL_IDAssignedToInvoice":"2"}""")).whenever(service).save(any())
        val achados = mutableListOf<Int?>(); val criados = mutableListOf<Int?>()
        emitirDuas(achados, criados, service)
        assertEquals(listOf<Int?>(9), achados)
        assertEquals(listOf<Int?>(10), criados)
        val enviado = org.mockito.kotlin.argumentCaptor<br.andrew.sap.model.sap.documents.DownPayment>()
        verify(service).save(enviado.capture())
        assertEquals("equalizar:713:abc|2", enviado.firstValue.U_operacao_portal)
        assertTrue("\"U_operacao_portal\":\"equalizar:713:abc|2\"" in OData().mapper.writeValueAsString(enviado.firstValue))
        verify(bankPlus, org.mockito.kotlin.times(1)).geraBoletos(any(), any(), any(), any(), any())
    }

    /** A parcela pode ter entrado: a falta de conexao na busca dela nao pode virar "nada gravado". */
    @Test
    fun `resposta perdida e busca sem conexao continuam incertas`() {
        val perdida = ResourceAccessException("timeout", java.net.SocketTimeoutException("Read timed out"))
        doReturn(odata("[]")).doThrow(org.springframework.web.client.ResourceAccessException("I/O error", java.net.ConnectException("Connection refused"))).whenever(service).get(any<br.andrew.sap.infrastructure.odata.Filter>())
        org.mockito.kotlin.doThrow(perdida).whenever(service).save(any())
        val andamento = AndamentoOperacao()
        val erro = assertThrows<Exception> { andamento.gravar { emitirDuas(mutableListOf(), mutableListOf()) } }
        assertSame(perdida, erro)
        assertEquals("RESULTADO_INCERTO", (andamento.falha(erro, "") as br.andrew.sap.services.comercial.operacao.ErroComCodigo).codigo)
    }

    @Test
    fun `parcela que nem saiu e nada gravado`() {
        doReturn(odata("[]")).whenever(service).get(any<br.andrew.sap.infrastructure.odata.Filter>())
        org.mockito.kotlin.doThrow(org.springframework.web.client.ResourceAccessException("I/O error", java.net.ConnectException("Connection refused"))).whenever(service).save(any())
        val andamento = AndamentoOperacao()
        val erro = assertThrows<Exception> { andamento.gravar { emitirDuas(mutableListOf(), mutableListOf()) } }
        assertTrue(andamento.falha(erro, "") is br.andrew.sap.services.abstracts.SapIndisponivelException)
    }

    @Test
    fun `resposta perdida do SAP acha o adiantamento gravado pela marca`() {
        doReturn(odata("[]"), odata("""[{"DocEntry":9,"DocNum":"90","CardCode":"C0001","DocDueDate":"2027-01-16","DocumentLines":[],"BPL_IDAssignedToInvoice":"2"}]"""), odata("""[{"DocEntry":10,"DocNum":"91","CardCode":"C0001","DocDueDate":"2027-01-16","DocumentLines":[],"BPL_IDAssignedToInvoice":"2"}]"""))
            .whenever(service).get(any<br.andrew.sap.infrastructure.odata.Filter>())
        org.mockito.kotlin.doThrow(org.springframework.web.client.ResourceAccessException("timeout")).whenever(service).save(any())
        val achados = mutableListOf<Int?>(); val criados = mutableListOf<Int?>()
        emitirDuas(achados, criados)
        assertEquals(listOf<Int?>(9), criados)
        assertEquals(listOf<Int?>(10), achados)
        verify(service, org.mockito.kotlin.times(1)).save(any())
    }
}
