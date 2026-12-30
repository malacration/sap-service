package br.andrew.sap.model.uzzipay

import br.andrew.sap.model.sap.comercial.InternalReconciliations
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.sap.documents.base.PixControleData
import br.andrew.sap.services.comercial.ParcelasAbertoService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.rastreio.CarimboPortal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** 17/12 as 20:30 em Porto Velho, quando no UTC ja e dia 18. */
class PixDepoisDas20hTest {
    @BeforeEach fun as2030() {
        CarimboPortal.zona = ZoneId.of("America/Porto_Velho")
        CarimboPortal.clock = Clock.fixed(Instant.parse("2026-12-18T00:30:00Z"), ZoneOffset.UTC)
    }
    @AfterEach fun depois() { CarimboPortal.clock = Clock.systemUTC() }

    private fun juros(vencimento: String) = Installment(LocalDate.parse(vencimento), 1000.0).calcularJurosPix(1.0)
    private fun vencimentoDoPix(vencimento: String) = RequestPixDueDate("Num1-Entry2-ins:1-oInvoices-1", ContaUzziPayPix().also { it.chavePix = "P" },
        BigDecimal.TEN, LocalDate.parse(vencimento), mock(), "1").getDueDate()

    @Test fun `titulo que vence hoje nao tem juros, e o vencido ontem conta ate amanha`() {
        assertEquals(listOf(0.0, 0.0, 20.0), listOf("2026-12-18", "2026-12-17", "2026-12-16").map(::juros))
        assertEquals(1L, Installment(LocalDate.parse("2026-12-16"), 1.0).diasAtraso())
    }

    @Test fun `vencimento do PIX conta do dia do negocio`() {
        assertEquals(listOf("2026-12-19", "2026-12-18", "2026-12-18"), listOf("2026-12-19", "2026-12-17", "2026-12-10").map(::vencimentoDoPix))
        assertEquals("2026-12-17T20:30:00-04:00", PixControleData.formatar(PixControleData.agora()))
    }

    @Test fun `conciliacao e parcelas em aberto usam o mesmo dia`() {
        assertEquals("2026-12-17", InternalReconciliations().reconDate)
        val odbc = mock<OdbcClient>().also { whenever(it.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf())) }
        ParcelasAbertoService(odbc).getAllBySql(7)
        verify(odbc).consultar(any(), argThat { this["data"] == "2026-12-14" }, any())
    }
}
