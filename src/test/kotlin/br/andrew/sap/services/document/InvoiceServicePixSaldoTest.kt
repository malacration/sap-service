package br.andrew.sap.services.document

import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.model.uzzipay.DataRetonroPixQrCode
import br.andrew.sap.model.uzzipay.RequestPixDueDate
import br.andrew.sap.model.uzzipay.RetonroPixQrCode
import br.andrew.sap.model.uzzipay.builder.RequestPixDueDateSemContaBuilder
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class InvoiceServicePixSaldoTest {
    private val banco = mock<DynamicPixQrCodeService>()
    private val parceiros = mock<BusinessPartnersService>()
    private val odbc = mock<OdbcClient>()
    private val service = spy(InvoiceService(mock(), mock(), mock(), mock(), banco, parceiros,
        mock(), mock(), mock(), mock(), mock()).also {
        it.travaPix = travaLocal()
        it.odbc = odbc
        it.camposPix = mock()
    })

    @BeforeEach
    fun configurar() {
        val conta = ContaUzziPayPix().apply {
            idFilial = 3
            cnpj = "00000000000000"
            chavePix = "teste"
            privateKey = "teste"
            consulta = "teste"
            contaContabilBanco = "teste"
        }
        RequestPixDueDateSemContaBuilder.setUzziPayEnvrioment(UzziPayEnvrioment().apply { contas = listOf(conta) })
        doReturn(OData(linkedMapOf("value" to """{"CardCode":"TEST","DocEntry":20,"DocNum":"20",
            "DocumentStatus":"bost_Open","BPL_IDAssignedToInvoice":"3","DocumentInstallments":[
            {"InstallmentId":1,"DueDate":"2030-12-31","Total":100.0}]}"""))).whenever(service).getById(20)
        whenever(parceiros.getById("'TEST'")).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"TEST","CardName":"Teste","BPFiscalTaxIDCollection":[{"TaxId4":"00000000000"}]}""")))
        doNothing().whenever(service).updatePixInstallments(eq(20), any())
    }

    @AfterEach
    fun limpar() = RequestPixDueDateSemContaBuilder.clearContasConfiguradas()

    @Test
    fun `nota paga em parte gera pix somente para o saldo`() {
        saldo("40.00")
        whenever(banco.genereateFor(any<RequestPixDueDate>())).thenReturn(
            DataRetonroPixQrCode(RetonroPixQrCode("pix-teste", "https://example.test", "ref-teste", null))
        )
        service.createPix(20, 1)
        argumentCaptor<RequestPixDueDate>().apply {
            verify(banco).genereateFor(capture())
            assertEquals(0, BigDecimal("40.00").compareTo(firstValue.getAmount().toBigDecimal()))
        }
        verify(service).updatePixInstallments(eq(20), any())
    }

    @Test
    fun `parcela paga nao gera pix`() {
        saldo("0.00")
        service.createPix(20, 1)
        verifyNoInteractions(banco)
    }

    @Test
    fun `saldo ausente impede a cobranca`() {
        saldo(null)
        assertThrows<IllegalStateException> { service.createPix(20, 1) }
        verifyNoInteractions(banco)
    }

    private fun saldo(valor: String?) {
        whenever(odbc.consultar(any(), eq(mapOf("nota" to 20)), any())).thenReturn(
            QueryResponse(rows = listOfNotNull(valor?.let { mapOf("Parcela" to 1, "Saldo" to it) }))
        )
    }
}
