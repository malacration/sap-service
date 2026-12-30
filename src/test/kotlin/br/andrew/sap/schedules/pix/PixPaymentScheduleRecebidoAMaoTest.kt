package br.andrew.sap.schedules.pix

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.dto.InstallmentPixConsulta
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService.Resultado
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** A consulta periódica do PIX ainda válido. O vencido fica em DownPaymentPixExpirationScheduleTest. */
class PixPaymentScheduleRecebidoAMaoTest {
    private val adiantamentos = mock<DownPaymentService>()
    private val banco = mock<PixPaymentVerificationService>()
    private val job = PixPaymentSchedule(mock(), adiantamentos, banco, ConsultaFinalPix(banco), travaLocal(), 60)

    @Test
    fun `so o recebido a mao deixa de ir ao banco`() {
        whenever(adiantamentos.getPixsGeradosParaConsulta(any())).thenReturn(listOf(10, 11).map {
            InstallmentPixConsulta(it, 1, documentoBase = 20, tipoDocumentoBase = 17) })
        listOf(10, 11).forEach {
            whenever(adiantamentos.getById(it)).thenReturn(OData(linkedMapOf("value" to
                """{"CardCode":"TEST","DocEntry":$it,"BPL_IDAssignedToInvoice":"1","DocumentStatus":"bost_Open","U_TX_DocTypeRef":17,
                    "U_TX_DocEntryRef":20,"DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-$it"}]}""")))
        }
        whenever(banco.recebimentoManual(argThat { docEntry == 10 })).thenReturn("66913")
        whenever(banco.consultar(any(), any())).thenReturn(PixPaymentVerificationService.Consulta(Transaction("tx"), mock()))
        whenever(banco.baixarSePago(any(), any(), any())).thenReturn(Resultado.SEM_PAGAMENTO)
        val gravadas = mutableListOf<Installment>()
        whenever(adiantamentos.updatePixInstallments(eq(10), any())).thenAnswer { gravadas += it.getArgument<List<Installment>>(1); Unit }

        job.executeAdiantamento()

        verify(banco, never()).consultar(argThat { docEntry == 10 }, any())
        verify(banco).consultar(argThat { docEntry == 11 }, any())
        assertEquals(null, gravadas.single().U_pix_proxima_consulta_em)
    }
}
