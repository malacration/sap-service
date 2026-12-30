package br.andrew.sap.schedules.pix

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.comercial.ConferenciaPixAdiantamento
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService.Resultado
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.time.LocalDate
import java.time.OffsetDateTime

class ConsultaFinalPixTest {
    private val pix = mock<PixPaymentVerificationService>()
    private val final = ConsultaFinalPix(pix)
    private val agora = OffsetDateTime.parse("2026-12-29T08:00:00-04:00")
    private val nota = Invoice("TEST", "2026-12-28", BPL_IDAssignedToInvoice = "1").also {
        it.docEntry = 10
        it.DocumentStatus = DocumentStatus.bost_Open
    }
    private val parcela = Installment(LocalDate.parse("2026-12-28"), 100.0).also {
        it.InstallmentId = 1
        it.U_pix_reference = "ref-teste"
        it.U_pix_consultar_ate = "2026-12-28T23:59:59-04:00"
        it.U_pix_due_date = it.U_pix_consultar_ate
    }
    private val gravadas = mutableListOf<String?>()
    private val pago = PixPaymentVerificationService.Consulta(Transaction("tx-teste").also { it.paid = true }, mock())

    private fun executar(data: OffsetDateTime = agora) {
        final.conferir(nota, parcela, data) { gravadas.add(it.U_pix_consulta_final) }
    }

    @Test
    fun `pagamento tardio baixa uma vez sem mudar vencimento`() {
        whenever(pix.consultar(nota, parcela)).thenReturn(pago)
        whenever(pix.baixarSePago(nota, parcela, pago)).thenReturn(Resultado.BAIXADO)
        executar()
        executar()
        verify(pix).consultar(nota, parcela)
        verify(pix).baixarSePago(nota, parcela, pago)
        assertEquals(listOf("1", "C"), gravadas)
        assertEquals("2026-12-28T23:59:59-04:00", parcela.U_pix_due_date)
    }

    @Test
    fun `falha de consulta reagenda com intervalos crescentes`() {
        whenever(pix.consultar(nota, parcela)).thenThrow(IllegalStateException("banco indisponível"))
        executar()
        executar(agora.plusMinutes(1))
        executar(agora.plusMinutes(15))
        executar(agora.plusMinutes(44))
        executar(agora.plusMinutes(45))
        assertEquals(listOf("1", "2", "3"), gravadas)
        verify(pix, times(3)).consultar(nota, parcela)
        verify(pix, never()).baixarSePago(any(), any(), any())
    }

    @Test
    fun `timeout na baixa deixa pix pago elegivel para nova tentativa`() {
        whenever(pix.consultar(nota, parcela)).thenReturn(pago)
        whenever(pix.baixarSePago(nota, parcela, pago))
            .thenThrow(IllegalStateException("timeout SAP"))
            .thenReturn(Resultado.BAIXADO)
        executar()
        executar(agora.plusMinutes(15))
        assertEquals(listOf("1", "2", "C"), gravadas)
        verify(pix, times(2)).consultar(nota, parcela)
    }

    @Test
    fun `pagamento sem baixa possivel encerra e nenhuma rotina volta a consultar`() {
        whenever(pix.consultar(nota, parcela)).thenReturn(pago)
        whenever(pix.baixarSePago(nota, parcela, pago)).thenReturn(Resultado.CONCILIACAO_MANUAL)
        executar()
        executar(agora.plusDays(2))
        assertEquals(listOf("1", "M"), gravadas)
        verify(pix).consultar(nota, parcela)
        parcela.U_pix_consultar_ate = "2027-01-28T23:59:59-04:00"
        parcela.U_pix_proxima_consulta_em = null
        assertFalse(parcela.podeConsultarPixPagamento(agora))
    }

    @Test
    fun `cancelamento deixa o pagamento para conciliacao manual`() {
        nota.Cancelled = Cancelled.tYES
        executar()
        verifyNoInteractions(pix)
        assertTrue(gravadas.isEmpty())
    }

    @Test
    fun `consulta antes de substituir barra pix pago e pix sem resposta`() {
        val conferencia = ConferenciaPixAdiantamento(pix)
        whenever(pix.baixarSePago(nota, parcela, pago)).thenReturn(Resultado.BAIXADO)
        whenever(pix.consultar(nota, parcela)).thenReturn(pago).thenThrow(IllegalStateException("timeout banco"))
        assertTrue(assertThrows<IllegalStateException> {
            conferencia.conferirSubstituicao(nota, listOf(parcela))
        }.message!!.contains("já foi pago"))
        verify(pix).baixarSePago(nota, parcela, pago)
        assertTrue(assertThrows<IllegalStateException> {
            conferencia.conferirSubstituicao(nota, listOf(parcela))
        }.message!!.contains("Não foi possível confirmar"))
        assertEquals("ref-teste", parcela.U_pix_reference)
    }

    @Test
    fun `somente resposta explicita do banco confirma que pix esta em aberto`() {
        val mapper = JacksonMappers.kotlin()
        val semEstado = mapper.readValue("""{"txId":"tx-teste"}""", Transaction::class.java)
        val emAberto = mapper.readValue("""{"txId":"tx-teste","paid":false}""", Transaction::class.java)
        val estadoNulo = mapper.readValue("""{"txId":"tx-teste","paid":null}""", Transaction::class.java)
        assertFalse(semEstado.situacaoPagamentoInformada)
        assertFalse(estadoNulo.situacaoPagamentoInformada)
        assertTrue(emAberto.situacaoPagamentoInformada)
    }

    @Test
    fun `registro recusado pelo SAP mantem o PIX fora da rotina e so tenta de novo depois de uma hora`() {
        val adiantamento = mock<br.andrew.sap.model.sap.documents.DownPayment>().also { whenever(it.docEntry).thenReturn(10) }
        whenever(pix.recebimentoManual(adiantamento)).thenReturn("66913")
        var tentativas = 0
        fun rodar(minutos: Long) {
            parcela.U_pix_conciliacao = null // relida do SAP
            assertTrue(final.recebidoAMao(adiantamento, listOf(parcela), agora.plusMinutes(minutos)) { tentativas++; error("SAP recusou") })
        }
        rodar(0); rodar(1); rodar(59)
        assertEquals(1, tentativas)
        rodar(60)
        assertEquals(2, tentativas)
    }

    @Test
    fun `registro aceito mas nao guardado pelo SAP nao e reenviado a cada minuto, e parcela em M nunca e escrita`() {
        val adiantamento = mock<br.andrew.sap.model.sap.documents.DownPayment>().also { whenever(it.docEntry).thenReturn(10) }
        whenever(pix.recebimentoManual(adiantamento)).thenReturn("66913")
        var gravacoes = 0
        fun rodar(minutos: Long, estado: String?, antes: String? = null) {
            parcela.U_pix_conciliacao = antes; parcela.U_pix_consulta_final = estado
            final.recebidoAMao(adiantamento, listOf(parcela), agora.plusMinutes(minutos)) { gravacoes++ }
        }
        listOf(0L, 1L, 59L).forEach { rodar(it, null) }
        assertEquals(1, gravacoes)
        rodar(60, null)
        assertEquals(2, gravacoes)
        whenever(pix.recebimentoManual(adiantamento)).thenReturn(null)
        rodar(61, null, "[RECEBIDO-A-MAO] Recebimento 66913")
        assertEquals(3, gravacoes) // outro texto: não espera
        listOf("66913", null).forEach {
            whenever(pix.recebimentoManual(adiantamento)).thenReturn(it)
            rodar(500, "M", "[RECEBIDO-A-MAO] antigo")
        }
        assertEquals(3, gravacoes)
        assertEquals("[RECEBIDO-A-MAO] antigo", parcela.U_pix_conciliacao)
    }
}
