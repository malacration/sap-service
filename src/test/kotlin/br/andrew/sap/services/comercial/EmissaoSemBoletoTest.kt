package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import br.andrew.sap.services.documents.DownPaymentService
import java.math.BigDecimal

/** Emissao interrompida depois de gravar a ODPI: a nova emissao avisa do adiantamento sem boleto em vez de esconder. */
class EmissaoSemBoletoTest {
    private val status = mock<StatusBoletoAdiantamentoService>()
    private val adiantamentos = mock<DownPaymentService> { on { boletoAutomatico }.thenReturn(true) }
    private val service = EmissaoAdiantamentoVendaFuturaService(mock(), mock(), adiantamentos, mock()).also { it.boletos = status }
    private fun adiantamento(doc: Int, pago: String = "0", cancelado: String = "N") =
        AdiantamentoContrato(doc, doc + 1000, "20261230", BigDecimal("500"), cancelado, "O", BigDecimal(pago), BigDecimal.ZERO, 0)

    @Test fun `aberto sem boleto vira aviso, com boleto e pago nao`() {
        whenever(status.consultar(eq(1), any())).thenReturn(listOf())
        whenever(status.consultar(eq(2), any())).thenReturn(listOf(StatusBoletoAdiantamento("123", "Aberto")))
        val avisos = service.semBoleto(listOf(adiantamento(1), adiantamento(2), adiantamento(3, pago = "500"), adiantamento(4, cancelado = "Y")), 2)
        assertEquals(1, avisos.size)
        assertTrue("DocEntry 1)" in avisos.single() && "sem boleto" in avisos.single(), avisos.toString())
        verify(status, never()).consultar(eq(3), any())
        verify(status, never()).consultar(eq(4), any())
    }

    @Test fun `falha na consulta do BankPlus avisa sem bloquear`() {
        whenever(status.consultar(any(), any())).thenThrow(BoletoNaoVerificadoException("fora"))
        assertTrue(service.semBoleto(listOf(adiantamento(1)), 2).single().startsWith("Não foi possível conferir"))
    }

    @Test fun `na previa a consulta que passa do prazo vira aviso e nao segura as outras`() {
        val solta = java.util.concurrent.CountDownLatch(1)
        whenever(status.consultar(eq(1), any())).thenAnswer { solta.await(); listOf<StatusBoletoAdiantamento>() }
        whenever(status.consultar(eq(2), any())).thenReturn(listOf())
        whenever(status.consultar(eq(3), any())).thenReturn(listOf(StatusBoletoAdiantamento("123", "Aberto")))
        val avisos = org.junit.jupiter.api.assertTimeoutPreemptively<List<String>>(java.time.Duration.ofSeconds(20)) {
            service.semBoletoNoPrazo(listOf(adiantamento(1), adiantamento(2), adiantamento(3)), 2, java.time.Duration.ofSeconds(2))
        }
        assertEquals(2, avisos.size, avisos.toString())
        assertTrue(avisos[0].startsWith("Não foi possível conferir") && "Nº 1001 " in avisos[0], avisos.toString())
        assertTrue("DocEntry 2)" in avisos[1] && "sem boleto" in avisos[1], avisos.toString())
        solta.countDown()
    }

    @Test fun `na previa sem adiantamento em aberto nao consulta o BankPlus`() {
        assertTrue(service.semBoletoNoPrazo(listOf(adiantamento(3, pago = "500")), 2).isEmpty())
        org.mockito.kotlin.verifyNoInteractions(status)
    }
}
