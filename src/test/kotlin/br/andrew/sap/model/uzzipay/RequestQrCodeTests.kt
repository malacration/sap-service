package br.andrew.sap.model.uzzipay

import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.sap.documents.base.PixControleData
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.*

class RequestQrCodeTests {

    val player = Payer(
        "123545546",
        "Cliente Teste",
        "exemplo@example.com",
        "Rua dos Bobos",
        "São Paulo",
        "SP",
        "12345678")
    val installment = Installment(LocalDate.now(), 100.00).also { it.InstallmentId = 666 }
    val document = Document("gabriel", "1", listOf(),"windson")
        .also {
            it.documentInstallments = listOf(installment)
            it.docEntry = 123
            it.docNum = "333"
            it.docObjectCode = DocumentTypes.oInvoices
        }
    @Test
    fun defragmentacaoDocEntryAndInstallId(){
        val request = RequestPixDueDate(
            installment.createExternalIdentifier(document),
            ContaUzziPayPix().also { it.chavePix = "" },
            100.00.toBigDecimal(),
            "2924-12-31",
            player,
            "1")

        Assertions.assertEquals(666,request.getInstallmentId())
        Assertions.assertEquals("333",request.docNum())
        Assertions.assertEquals("oInvoices",request.docType())
        Assertions.assertEquals(123,request.docEntry())
        Assertions.assertTrue(
            request.externalIdentifier.contains("Num333-Entry123-ins:666-oInvoices"))
        Assertions.assertEquals("", Installment.reverseExternalIdentifier(""))
    }

    @Test
    fun dataHojeRetornaUmDiaMais(){
        val request = RequestPixDueDate(
            installment.createExternalIdentifier(document),
            ContaUzziPayPix().also { it.chavePix = "" },
            100.00.toBigDecimal(),
            LocalDate.now(),
            player,
            "1")
        val saida = SimpleDateFormat("yyyy-MM-dd")
            .format(Date.from(LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant()))
        Assertions.assertEquals(saida,request.getDueDate())
    }

    @Test
    fun gerarNovaChavePix_deveSanitizarControleDeConsulta() {
        val vencimento = LocalDate.now().plusDays(2)
        installment.U_pix_proxima_consulta_em = "2026-03-19T10:00:00"
        installment.U_pix_consultar_ate = "2026-03-19T12:00:00"

        document.setPix(
            RequestPixDueDate(
                installment.createExternalIdentifier(document),
                ContaUzziPayPix().also { it.chavePix = "" },
                100.00.toBigDecimal(),
                vencimento,
                player,
                "1"
            ),
            DataRetonroPixQrCode(RetonroPixQrCode("pix", "https://pix", "ref-456", null))
        )

        Assertions.assertTrue(!installment.U_pix_proxima_consulta_em.isNullOrBlank())
        val limiteEsperado = PixControleData.formatar(
            vencimento.atTime(LocalTime.MAX).atZone(PixControleData.ZONA).toOffsetDateTime()
        )
        Assertions.assertEquals(limiteEsperado, installment.U_pix_consultar_ate)
    }
}
