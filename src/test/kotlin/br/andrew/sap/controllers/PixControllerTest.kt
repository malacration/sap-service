package br.andrew.sap.controllers

import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.comercial.PixRequestAdiantamento
import br.andrew.sap.model.dto.PixGeradoResponse
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.model.uzzipay.DataRetonroPixQrCode
import br.andrew.sap.model.uzzipay.RequestPixImmediate
import br.andrew.sap.model.uzzipay.RetonroPixQrCode
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.TransactionsPixService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.travaLocal
import java.math.BigDecimal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import br.andrew.sap.controllers.financeiro.PixController

class PixControllerTest {

    private val pixDynamicService = mock(DynamicPixQrCodeService::class.java)
    private val adiantamentoService = mock(DownPaymentService::class.java)

    private val controller = PixController(
        mock(TransactionsPixService::class.java),
        mock(InvoiceService::class.java),
        mock(PixPaymentVerificationService::class.java),
        pixDynamicService,
        adiantamentoService,
        "PIX-ITEM",
        66,
        0.0
    ).also { it.travaPix = travaLocal(); it.saldoPixPedido = mock(br.andrew.sap.services.uzzipay.SaldoPixPedidoService::class.java); it.camposPix = mock(br.andrew.sap.services.uzzipay.PixCamposSap::class.java) }

    private val user = User(
        "1",
        "Tester",
        UserOriginEnum.EmployeesInfo,
        "tester",
        bussinesPlace = listOf()
    )

    @BeforeEach
    fun setup() {
        PixRequestAdiantamento.clearContasConfiguradas()
        val conta = ContaUzziPayPix().also {
            it.idFilial = 3
            it.cnpj = "12345678000190"
            it.chavePix = "PIX-OK"
            it.privateKey = "private-key"
            it.consulta = "consulta"
            it.contaContabilBanco = "conta"
        }
        PixRequestAdiantamento.setUzziPayEnvrioment(UzziPayEnvrioment().also { it.contas = listOf(conta) })
        whenever(adiantamentoService.get(any<Filter>())).thenReturn(odata(listOf<Any>()))
    }

    @Test
    fun falhaNaUzzipayNaoCriaAdiantamento() {
        whenever(pixDynamicService.genereateFor(any<RequestPixImmediate>()))
            .thenThrow(RuntimeException("Falha de comunicação com a uzzipay"))

        val erro = assertThrows<RuntimeException> { controller.gerarChavePixByValor(request(), user) }

        assertTrue((erro.message ?: "").contains("uzzipay"))
        verify(adiantamentoService, never()).save(any())
    }

    @Test
    fun fluxoFelizGeraPixAntesDeSalvarAdiantamento() {
        whenever(pixDynamicService.genereateFor(any<RequestPixImmediate>())).thenReturn(retornoPix())
        whenever(adiantamentoService.save(any())).thenReturn(odataAdiantamentoSalvo())
        whenever(adiantamentoService.getById(321)).thenReturn(odataAdiantamentoComParcelas())

        val response = controller.gerarChavePixByValor(request(), user)

        assertEquals("ref-123", response.U_pix_reference)
        assertEquals(321, response.docEntry)
        val ordem = inOrder(pixDynamicService, adiantamentoService)
        ordem.verify(pixDynamicService).genereateFor(any<RequestPixImmediate>())
        ordem.verify(adiantamentoService).save(any())
        verify(adiantamentoService).updatePixInstallments(eq(321), any())
        verify(adiantamentoService, never()).estornarPorDevolucao(any(), any())
    }

    @Test
    fun falhaAoGravarPixDePedidoPreservaReferenciaParaConciliacao() {
        whenever(pixDynamicService.genereateFor(any<RequestPixImmediate>())).thenReturn(retornoPix())
        whenever(adiantamentoService.save(any())).thenReturn(odataAdiantamentoSalvo())
        whenever(adiantamentoService.getById(321)).thenReturn(odataAdiantamentoComParcelas())
        doThrow(RuntimeException("SAP retornou sucesso, mas não persistiu os dados PIX"))
            .whenever(adiantamentoService).updatePixInstallments(eq(321), any())

        val erro = assertThrows<RuntimeException> { controller.gerarChavePixByValor(request(), user) }

        assertTrue((erro.message ?: "").contains("conciliação manual"))
        verify(adiantamentoService, never()).estornarPorDevolucao(any(), any())
        org.mockito.kotlin.argumentCaptor<br.andrew.sap.model.sap.documents.DownPayment>().apply {
            verify(adiantamentoService).save(capture())
            assertTrue(firstValue.comments.orEmpty().contains("[PIX-REF:ref-123]"))
        }
    }

    @Test
    fun falhaNoEstornoOrientaDevolucaoManualComDocNum() {
        whenever(pixDynamicService.genereateFor(any<RequestPixImmediate>())).thenReturn(retornoPix())
        whenever(adiantamentoService.save(any())).thenReturn(odataAdiantamentoSalvo())
        whenever(adiantamentoService.getById(321)).thenReturn(odataAdiantamentoComParcelas())
        doThrow(RuntimeException("SAP retornou sucesso, mas não persistiu os dados PIX"))
            .whenever(adiantamentoService).updatePixInstallments(eq(321), any())
        whenever(adiantamentoService.estornarPorDevolucao(any(), any()))
            .thenThrow(RuntimeException("sem permissao"))

        val avulso = PixRequestAdiantamento("TEST", BigDecimal("82.00"), 3)
        val erro = assertThrows<Exception> { controller.gerarChavePixByValor(avulso, user) }

        assertTrue((erro.message ?: "").contains("654"))
        assertTrue((erro.message ?: "").contains("devolucao manual"))
    }

    @Test
    fun doisCliquesNoMesmoPedidoSoGeramUmPix() {
        val chegouAoBanco = CountDownLatch(1)
        val continuar = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        whenever(pixDynamicService.genereateFor(any<RequestPixImmediate>())).thenAnswer {
            chegouAoBanco.countDown()
            check(continuar.await(5, TimeUnit.SECONDS))
            retornoPix()
        }
        whenever(adiantamentoService.save(any())).thenReturn(odataAdiantamentoSalvo())
        whenever(adiantamentoService.getById(321)).thenReturn(odataAdiantamentoComParcelas())
        try {
            val primeira = executor.submit<PixGeradoResponse> { controller.gerarChavePixByValor(request(), user) }
            assertTrue(chegouAoBanco.await(5, TimeUnit.SECONDS))
            assertThrows<ContratoOcupadoException> { controller.gerarChavePixByValor(request(), user) }
            continuar.countDown()
            primeira.get(5, TimeUnit.SECONDS)
            verify(pixDynamicService).genereateFor(any<RequestPixImmediate>())
            verify(adiantamentoService).save(any())
        } finally {
            continuar.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun campoSapAusenteImpedeEmissaoNoBanco() {
        doThrow(IllegalStateException("Campos PIX ausentes")).whenever(controller.camposPix).exigir()
        assertThrows<IllegalStateException> { controller.gerarChavePixByValor(request(), user) }
        verify(pixDynamicService, never()).genereateFor(any<RequestPixImmediate>())
    }

    @Test
    fun adiantamentoAbertoIndicaONumeroParaOCancelamento() {
        whenever(adiantamentoService.get(any<Filter>())).thenReturn(
            odata("""[{"CardCode":"TEST","BPL_IDAssignedToInvoice":"3","DocEntry":321,"DocNum":"654",
                "DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-1"}]}]""")
        )

        val erro = assertThrows<IllegalStateException> { controller.gerarChavePixByValor(request(), user) }

        assertTrue(erro.message.orEmpty().contains("adiantamento Nº 654"))
        assertTrue(erro.message.orEmpty().contains("financeiro o cancelamento"))
        verify(controller.saldoPixPedido, never()).exigirDisponivel(any(), any())
        verify(pixDynamicService, never()).genereateFor(any<RequestPixImmediate>())
    }

    @Test
    fun saldoInsuficienteDoPedidoImpedeEmissaoNoBanco() {
        doThrow(br.andrew.sap.services.comercial.PedidoRecusadoException("sem saldo"))
            .whenever(controller.saldoPixPedido).exigirDisponivel(eq(987), any())
        assertThrows<br.andrew.sap.services.comercial.PedidoRecusadoException> { controller.gerarChavePixByValor(request(), user) }
        verify(pixDynamicService, never()).genereateFor(any<RequestPixImmediate>())
        verify(adiantamentoService, never()).save(any())
    }

    @Test
    fun outroTipoDeDocumentoNaoPassaSemConferirSaldo() {
        listOf(DocumentTypes.oQuotations, DocumentTypes.oInvoices, DocumentTypes.oDownPayments).forEach { tipo ->
            val outro = PixRequestAdiantamento("C-001", BigDecimal("82.00"), 3, 987, tipo)
            assertThrows<br.andrew.sap.services.comercial.PedidoRecusadoException> { controller.gerarChavePixByValor(outro, user) }
        }
        verify(pixDynamicService, never()).genereateFor(any<RequestPixImmediate>())
        verify(adiantamentoService, never()).save(any())
    }

    private fun request(): PixRequestAdiantamento {
        return PixRequestAdiantamento(
            cardCode = "C-001",
            valor = BigDecimal("82.00"),
            idFilial = 3,
            docEntry = 987,
            documentTypes = DocumentTypes.oOrders
        )
    }

    private fun retornoPix(): DataRetonroPixQrCode {
        return DataRetonroPixQrCode(RetonroPixQrCode("pix-copia-cola", "https://pix", "ref-123", null))
    }

    private fun odataAdiantamentoSalvo(): OData {
        return odata("""{"CardCode":"C-001","BPL_IDAssignedToInvoice":"3","DocEntry":321,"DocNum":"654"}""")
    }

    private fun odataAdiantamentoComParcelas(): OData {
        return odata(
            """{"CardCode":"C-001","BPL_IDAssignedToInvoice":"3","DocEntry":321,"DocNum":"654",
                "DocumentInstallments":[{"InstallmentId":1,"DueDate":"2026-07-17","Total":82.0}]}"""
        )
    }

    private fun odata(value: Any?): OData {
        val backing = LinkedHashMap<String, Any?>()
        backing["value"] = value
        return OData(backing)
    }
}
