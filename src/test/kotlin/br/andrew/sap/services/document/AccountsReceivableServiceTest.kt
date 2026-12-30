package br.andrew.sap.services.document

import br.andrew.sap.model.exceptions.PixPaymentAmountExceededException
import br.andrew.sap.model.exceptions.PixPaymentDocumentClosedOrBlockedException
import br.andrew.sap.model.bank.Payment
import br.andrew.sap.model.bankplus.Boleto
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.bank.IncomingPaymentService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.journal.JournalEntriesService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import br.andrew.sap.services.documents.AccountsReceivableService

class AccountsReceivableServiceTest {

    @Test
    fun baixaPixByTraduzErroQuandoValorInformadoPeloBancoEhMaiorQueValorDaInvoice() {
        val service = newService()
        val batchService = service.second
        val original = RuntimeException("1320000747 - Payment amount is greter than invoice amount")
        whenever(batchService.run(any<BatchList>())).thenThrow(original)

        val (conta, invoice, installment, transaction) = newScenario(bankAmount = 120.0)

        val erro = assertThrows<PixPaymentAmountExceededException> {
            service.first.baixaPixBy(invoice, installment, transaction, conta)
        }

        assertEquals(
            "O valor informado pelo banco é maior que o valor da invoice. Valor da invoice: 100,00. Valor informado pelo banco: 120,00.",
            erro.message
        )
        assertSame(original, erro.cause)
    }

    @Test
    fun baixaPixByIncluiTenteNovamenteQuandoValoresFormatadosForemIguais() {
        val service = newService()
        val batchService = service.second
        val original = RuntimeException("1320000747 - Payment amount is greter than invoice amount")
        whenever(batchService.run(any<BatchList>())).thenThrow(original)

        val (conta, invoice, installment, transaction) = newScenario(bankAmount = 100.004)

        val erro = assertThrows<PixPaymentAmountExceededException> {
            service.first.baixaPixBy(invoice, installment, transaction, conta)
        }

        assertEquals(
            "O valor informado pelo banco é maior que o valor da invoice. Valor da invoice: 100,00. Valor informado pelo banco: 100,00. Tente novamente.",
            erro.message
        )
        assertSame(original, erro.cause)
    }

    @Test
    fun baixaPixByTraduzErroQuandoDocumentoJaEstaFechadoOuBloqueado() {
        val service = newService()
        val batchService = service.second
        val original = RuntimeException("invoice is already closed or blocked")
        whenever(batchService.run(any<BatchList>())).thenThrow(original)

        val (conta, invoice, installment, transaction) = newScenario(bankAmount = 100.0)

        val erro = assertThrows<PixPaymentDocumentClosedOrBlockedException> {
            service.first.baixaPixBy(invoice, installment, transaction, conta)
        }

        assertEquals(
            "O Documento esta fechado ou cancelado, tente novamente.",
            erro.message
        )
        assertSame(original, erro.cause)
    }

    @Test
    fun baixaPixByMantemErroOriginalQuandoMensagemNaoEhDoValorMaiorQueInvoiceNemDocumentoFechado() {
        val service = newService()
        val batchService = service.second
        val original = RuntimeException("erro generico do SAP")
        whenever(batchService.run(any<BatchList>())).thenThrow(original)

        val (conta, invoice, installment, transaction) = newScenario(bankAmount = 120.0)

        val erro = assertThrows<Exception> {
            service.first.baixaPixBy(invoice, installment, transaction, conta)
        }

        assertSame(original, erro)
    }

    @Test
    fun soRecebimentoDeAdiantamentoDeContratoNasceComAMarcaDoBoleto() {
        val (service, batch) = newService()
        val (conta, invoice, installment, transaction) = newScenario(bankAmount = 100.0)
        fun adiantamento(contrato: Int?) = DownPayment("C0001", "2026-05-13", BPL_IDAssignedToInvoice = "1").also {
            it.docEntry = 11
            it.docObjectCode = DocumentTypes.oDownPayments
            it.U_venda_futura = contrato
        }
        listOf(invoice, adiantamento(null), adiantamento(7)).forEach { service.baixaPixBy(it, installment, transaction, conta) }

        val lotes = argumentCaptor<BatchList>()
        verify(batch, times(3)).run(lotes.capture())
        assertEquals(listOf(null, null, AccountsReceivableService.MARCA_BOLETO),
            lotes.allValues.map { (it.first().payload as Payment).remarks })
    }

    @Test
    fun marcaDoBoletoEAvisoDoFinanceiroVaoJuntosEmAte254Caracteres() {
        val (service, batch) = newService()
        val (conta, _, installment, transaction) = newScenario(bankAmount = 100.0)
        val adiantamento = DownPayment("C0001", "2026-05-13", BPL_IDAssignedToInvoice = "1").also {
            it.docEntry = 11
            it.docObjectCode = DocumentTypes.oDownPayments
            it.U_venda_futura = 7
        }
        val longo = "[PIX-CONCILIAR] " + "x".repeat(300)
        listOf("[PIX-CONCILIAR] aviso", longo).forEach { service.baixaPixBy(adiantamento, installment, transaction, conta, it) }

        val lotes = argumentCaptor<BatchList>()
        verify(batch, times(2)).run(lotes.capture())
        assertEquals(listOf("${AccountsReceivableService.MARCA_BOLETO} [PIX-CONCILIAR] aviso", "${AccountsReceivableService.MARCA_BOLETO} $longo".take(254)),
            lotes.allValues.map { (it.first().payload as Payment).remarks })
    }

    @Test
    fun falhaNoBankPlusDepoisDaBaixaNaoViraErroDoRecebimento() {
        val bankPlus = mock(BankPlusService::class.java)
        val service = AccountsReceivableService(mock(IncomingPaymentService::class.java), mock(BatchService::class.java),
            mock(JournalEntriesService::class.java), bankPlus)
        val (conta, invoice, installment, transaction) = newScenario(bankAmount = 100.0)
        whenever(bankPlus.getBoletosBy(invoice)).thenReturn(listOf(Boleto().also { it.id = 1; it.numeroDaParcela = 1 }))
        whenever(bankPlus.cancelarBoleto(any(), any())).thenThrow(RuntimeException("fora do ar"))
        assertSame(transaction, service.baixaPixBy(invoice, installment, transaction, conta))
    }

    private fun newService(): Pair<AccountsReceivableService, BatchService> {
        val incomingPaymentService = mock(IncomingPaymentService::class.java)
        val batchService = mock(BatchService::class.java)
        val journalEntriesService = mock(JournalEntriesService::class.java)
        val bankPlusService = mock(BankPlusService::class.java)
        return AccountsReceivableService(
            incomingPaymentService,
            batchService,
            journalEntriesService,
            bankPlusService
        ) to batchService
    }

    private fun newScenario(bankAmount: Double): Quadruple<ContaUzziPayPix, Invoice, Installment, Transaction> {
        val conta = ContaUzziPayPix().also {
            it.contaContabilBanco = "1.1.1.01"
        }
        val invoice = Invoice("C0001", "2026-05-13", BPL_IDAssignedToInvoice = "1").also {
            it.docEntry = 10
            it.docObjectCode = DocumentTypes.oInvoices
        }
        val installment = Installment(null, 100.0).also {
            it.InstallmentId = 1
        }
        val transaction = Transaction("pix-123").also {
            it.paid = true
            it.receivedAmount = bankAmount
            it.paymentDate = "2026-05-13"
        }
        return Quadruple(conta, invoice, installment, transaction)
    }
}

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)
