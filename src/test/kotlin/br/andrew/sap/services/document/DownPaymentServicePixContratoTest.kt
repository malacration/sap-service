package br.andrew.sap.services.document

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.bank.IncomingPaymentService
import br.andrew.sap.services.bank.PaymentTermsTypesService
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.sap.documents.base.PixControleData
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.model.uzzipay.RequestPixDueDate
import br.andrew.sap.model.uzzipay.builder.RequestPixDueDateSemContaBuilder
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.whenever
import org.springframework.web.client.RestTemplate

/**
 * A taxa de mora chega ao endpoint e precisa atravessar ate a geracao do QR Code — era
 * exatamente esse repasse que faltava e fazia o contrato de venda futura sair sem juros.
 */
class DownPaymentServicePixContratoTest {

    private val parceiros = mock(BusinessPartnersService::class.java)
    private val qrCode = mock(DynamicPixQrCodeService::class.java)
    private val odbc = mock(br.andrew.sap.services.odbc.OdbcClient::class.java)
    private val service = spy(
        DownPaymentService(
            mock(SapEnvrioment::class.java),
            mock(SqlQueriesService::class.java),
            mock(OrdersService::class.java),
            mock(PaymentTermsTypesService::class.java),
            mock(BankPlusService::class.java),
            mock(IncomingPaymentService::class.java),
            mock(CreditNotesService::class.java),
            mock(BatchService::class.java),
            mock(JournalEntriesService::class.java),
            qrCode,
            parceiros,
            "VF-ITEM",
            66,
            "none",
            mock(RestTemplate::class.java),
            mock(AuthService::class.java)
        ).also { it.odbc = odbc; it.camposPix = mock(br.andrew.sap.services.uzzipay.PixCamposSap::class.java) }
    )

    @Test
    fun `repassa a taxa de mora para a geracao do pix e para a montagem dos boletos`() {
        prepara()

        service.createPixByContratoVendaFutura(10, 0.1)

        verify(service).createPix(any(), eq(listOf()), eq(0.1))
        verify(service).getByContratoVendaFuturaStatus(10, 0.1)
    }

    @Test
    fun `sem taxa informada mantem o comportamento sem juros`() {
        prepara()

        service.createPixByContratoVendaFutura(10)

        verify(service).createPix(any(), eq(listOf()), eq(0.0))
        verify(service).getByContratoVendaFuturaStatus(10, 0.0)
    }

    @Test
    fun `ignora adiantamento fechado ou cancelado`() {
        val fechado = adiantamentoDoContrato().also { it.DocumentStatus = DocumentStatus.bost_Close }
        val cancelado = adiantamentoDoContrato().also { it.Cancelled = Cancelled.tYES }
        doReturn(listOf<Document>(fechado, cancelado)).whenever(service).getByContratoVendaFutura(eq(10), any())
        doReturn(listOf<br.andrew.sap.model.self.vendafutura.BoletoVf>())
            .whenever(service).getByContratoVendaFuturaStatus(eq(10), any())

        service.createPixByContratoVendaFutura(10, 0.1)

        verify(service, never()).createPix(any(), any(), any())
    }

    private fun valorDoPix(saldo: String?, juros: Double = 0.0, vencimento: java.time.LocalDate = java.time.LocalDate.now().plusDays(5)): String? {
        RequestPixDueDateSemContaBuilder.setUzziPayEnvrioment(UzziPayEnvrioment().also { env -> env.contas = listOf(ContaUzziPayPix().also {
            it.cnpj = "12345678000190"; it.idFilial = 3; it.chavePix = "PIX"; it.privateKey = "k"; it.consulta = "c"; it.contaContabilBanco = "b" }) })
        whenever(parceiros.getById(any<String>())).doReturn(OData(linkedMapOf("value" to """{"CardCode":"C-001","CardName":"Cliente","BPFiscalTaxIDCollection":[{"TaxId4":"12345678901"}]}""")))
        whenever(odbc.consultar(any(), eq(mapOf("adiantamento" to 321)), any())).doReturn(QueryResponse(rows = listOfNotNull(saldo?.let { mapOf("Parcela" to 1, "Saldo" to it) })))
        var valor: String? = null
        whenever(qrCode.genereateFor(any<RequestPixDueDate>())).thenAnswer { valor = it.getArgument<RequestPixDueDate>(0).getAmount(); error("para aqui") }
        val adiantamento = adiantamentoDoContrato().also {
            it.documentInstallments = listOf(Installment(vencimento, 1000.0).also { p -> p.InstallmentId = 1 })
        }
        try { service.createPix(adiantamento, listOf(), juros) } catch (e: IllegalStateException) { if (e.message != "para aqui") throw e }
            finally { RequestPixDueDateSemContaBuilder.clearContasConfiguradas() }
        return valor
    }

    @Test
    fun `PIX de adiantamento pago em parte cobra so o que falta, com os juros sobre a falta`() {
        assertEquals("400.50", valorDoPix("400.500000"))
        assertEquals("1000.00", valorDoPix("1000"))
        // vencido ha 9 dias, contado ate amanha: 10 dias a 1% sobre 400
        assertEquals("440.00", valorDoPix("400", 1.0, PixControleData.hoje().minusDays(9)))
        listOf("0", "0.01").forEach { assertEquals(null, valorDoPix(it), it) }
        assertTrue(assertThrows<IllegalStateException> { valorDoPix(null) }.message!!.contains("conferir o saldo"))
    }

    @Test
    fun `o saldo lido nao vai no JSON da parcela`() {
        val json = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().writeValueAsString(Installment(null, 10.0).also { it.valorEmAberto = java.math.BigDecimal("3") })
        assertFalse("berto" in json || "Cobrar" in json, json)
    }

    private fun brCode(valor: String?) = "000201010212" + (valor?.let { "54%02d%s".format(it.length, it) } ?: "") + "5802BR5907EMPRESA"

    @Test
    fun `o valor cobrado sai do proprio PIX, e nao do saldo de hoje`() {
        val parcela = Installment(null, 1000.0).also { it.valorEmAberto = java.math.BigDecimal("400"); it.U_pix_textContent = brCode("1000.00") }
        assertEquals(java.math.BigDecimal("1000.00"), parcela.valorCobradoPix())
        val boleto = br.andrew.sap.model.self.vendafutura.BoletoVf.from(adiantamentoDoContrato(), parcela)
        val mapper = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()
        assertEquals(1000.0, mapper.readTree(mapper.writeValueAsString(boleto))["ValorCobradoPix"].asDouble())
        val gerado = mapper.readTree(mapper.writeValueAsString(br.andrew.sap.model.dto.PixGeradoResponse(parcela, 0.0)))
        assertEquals(1000.0, gerado["ValorCobradoPix"].asDouble())

        // codigo sem valor, ilegivel ou sem PIX: ausente, nunca o valor do titulo
        listOf(brCode(null), brCode("abc"), brCode("0.00"), "0002010102125410", "https://pix", "", null).forEach { codigo ->
            parcela.U_pix_textContent = codigo
            assertEquals(null, parcela.valorCobradoPix(), codigo)
            assertFalse("ValorCobradoPix" in mapper.writeValueAsString(br.andrew.sap.model.self.vendafutura.BoletoVf.from(adiantamentoDoContrato(), parcela)))
        }
    }

    @Test
    fun `o PIX que acabou de sair informa o valor pedido, com juros`() {
        val conta = ContaUzziPayPix().also { it.cnpj = "12345678000190"; it.chavePix = "PIX" }
        val pedido = RequestPixDueDate("Num1-Entry2-ins:1-oDownPayments-1", conta, java.math.BigDecimal("440.00"), java.time.LocalDate.now().plusDays(1),
            mock(br.andrew.sap.model.uzzipay.Payer::class.java), "12345678000190")
        val parcela = Installment(null, 1000.0).setPix(pedido, br.andrew.sap.model.uzzipay.DataRetonroPixQrCode(
            br.andrew.sap.model.uzzipay.RetonroPixQrCode(brCode(null), "https://pix", "ref", null)))
        assertEquals(java.math.BigDecimal("440.00"), parcela.valorCobradoPix())
        assertFalse("PixEmitido" in br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().writeValueAsString(parcela))
    }

    private fun prepara() {
        doReturn(listOf<Document>(adiantamentoDoContrato()))
            .whenever(service).getByContratoVendaFutura(eq(10), any())
        doReturn(odataAdiantamento()).whenever(service).getById(321)
        doReturn(listOf<br.andrew.sap.model.sap.documents.base.Installment>())
            .whenever(service).createPix(any(), any(), any())
        doReturn(listOf<br.andrew.sap.model.self.vendafutura.BoletoVf>())
            .whenever(service).getByContratoVendaFuturaStatus(eq(10), any())
    }

    private fun adiantamentoDoContrato(): DownPayment {
        return DownPayment(
            "C-001",
            "2026-07-16",
            listOf(Product("VF-ITEM", "1", "1000.00", 66)),
            "3"
        ).also {
            it.docEntry = 321
            it.docNum = "654"
            it.docObjectCode = DocumentTypes.oDownPayments
            it.DocumentStatus = DocumentStatus.bost_Open
            it.U_venda_futura = 10
        }
    }

    private fun odataAdiantamento(): OData {
        val backing = LinkedHashMap<String, Any?>()
        backing["value"] = """{"CardCode":"C-001","BPL_IDAssignedToInvoice":"3","DocEntry":321}"""
        return OData(backing)
    }
}
