package br.andrew.sap.schedules.pix

import br.andrew.sap.model.bankplus.Boleto
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class BoletoAposPixScheduleTest {
    private val odbc = mock<OdbcClient>()
    private val bankPlus = mock<BankPlusService>()
    private val historico = mock<HistoricoContratoService>()
    private val job = BoletoAposPixSchedule(odbc, bankPlus, travaLocal(), historico)
    private val daParcela = boleto(1, 1, "Confirmado")

    private fun boleto(id: Int, parcela: Int, status: String) = Boleto().also {
        it.id = id; it.numeroDaParcela = parcela; it.statusDescricao = status
    }

    private fun linha(revisar: Int = 0, avisado: Int = 0, aguardando: Int = 0) = QueryResponse(rows = listOf(mapOf("Adiantamento" to 10, "Numero" to 20, "Filial" to 4,
        "Contrato" to 7, "Parcela" to 1, "Revisar" to revisar, "Avisado" to avisado, "Aguardando" to aguardando)))

    @Test
    fun `cancela so o boleto ativo da parcela e insiste ate a situacao mudar no BankPlus`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(linha(), linha(), linha(), linha(), QueryResponse())
        whenever(bankPlus.getBoletosBy("4", "10", OrigemBoletoEnum.adiantamento, true))
            .thenReturn(listOf(daParcela, boleto(2, 2, "Confirmado"), boleto(3, 1, "Cancelado")))
        repeat(3) { job.executar() }
        verify(bankPlus, times(2)).cancelarBoleto(daParcela, true)
        verify(bankPlus, times(2)).cancelarBoleto(any(), any())
        verifyNoInteractions(historico)
    }

    @Test
    fun `falha do BankPlus nao derruba a rodada e a seguinte tenta de novo`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(linha())
        whenever(bankPlus.getBoletosBy("4", "10", OrigemBoletoEnum.adiantamento, true)).thenReturn(listOf(daParcela))
        whenever(bankPlus.cancelarBoleto(daParcela, true)).thenThrow(IllegalStateException("fora do ar")).thenReturn(null)
        repeat(2) { job.executar() }
        verify(bankPlus, times(2)).cancelarBoleto(daParcela, true)
    }

    @Test
    fun `parcela ainda com saldo avisa a cobranca e nao cancela`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(linha(revisar = 1))
        job.executar()
        verifyNoInteractions(bankPlus)
        verify(historico).registrar(eq(7), eq(TipoEventoContrato.PIX_BOLETO_REVISAR), any(), anyOrNull(), any(), anyOrNull(),
            anyOrNull(), anyOrNull(), eq("PIX_BOLETO_REVISAR-10-1"), eq(true))
    }

    @Test
    fun `sem mudar de situacao por horas avisa uma vez e passa a pedir de novo a cada seis horas`() {
        var agora = java.time.Instant.parse("2026-12-29T10:00:00Z")
        job.agora = { agora }
        whenever(bankPlus.getBoletosBy("4", "10", OrigemBoletoEnum.adiantamento, true)).thenReturn(listOf(daParcela))
        var pedidos = 0
        fun rodada(minutos: Long, avisado: Int, pede: Boolean, avisos: Int) {
            agora = agora.plusSeconds(minutos * 60)
            whenever(odbc.consultar(any(), any(), any())).thenReturn(linha(avisado = avisado))
            job.executar()
            if (pede) pedidos++
            verify(bankPlus, times(pedidos)).cancelarBoleto(daParcela, true)
            verify(historico, times(avisos)).registrar(eq(7), eq(TipoEventoContrato.PIX_BOLETO_REVISAR), any(), anyOrNull(), any(),
                anyOrNull(), anyOrNull(), anyOrNull(), eq("PIX_BOLETO_REVISAR-10-1"), eq(true))
        }
        // tentativa que falhou nao conta como pedido aceito
        whenever(bankPlus.cancelarBoleto(daParcela, true)).thenThrow(IllegalStateException("fora do ar"))
            .thenThrow(IllegalStateException("fora do ar")).thenReturn(null)
        rodada(0, avisado = 0, pede = true, avisos = 0)
        rodada(300, avisado = 0, pede = true, avisos = 0)
        // primeiro pedido aceito: as seis horas comecam aqui
        rodada(5, avisado = 0, pede = true, avisos = 0)
        rodada(5, avisado = 0, pede = true, avisos = 0)
        rodada(354, avisado = 0, pede = true, avisos = 0)
        rodada(1, avisado = 0, pede = false, avisos = 1)
        rodada(5, avisado = 1, pede = false, avisos = 1)
        rodada(353, avisado = 1, pede = false, avisos = 1)
        rodada(1, avisado = 1, pede = true, avisos = 1)
        rodada(5, avisado = 1, pede = false, avisos = 1)
    }

    @Test
    fun `pedido que nunca e aceito avisa a cobranca uma vez depois de seis horas e segue tentando`() {
        listOf<(BankPlusService) -> Unit>(
            { whenever(it.getBoletosBy("4", "10", OrigemBoletoEnum.adiantamento, true)).thenReturn(listOf(daParcela))
              whenever(it.cancelarBoleto(daParcela, true)).thenThrow(IllegalStateException("recusado")) },
            { whenever(it.getBoletosBy("4", "10", OrigemBoletoEnum.adiantamento, true)).thenReturn(listOf()) },
        ).forEach { falha ->
            val banco = mock<BankPlusService>().also(falha)
            val avisos = mock<HistoricoContratoService>()
            var agora = java.time.Instant.parse("2026-12-29T10:00:00Z")
            val job = BoletoAposPixSchedule(odbc, banco, travaLocal(), avisos).also { it.agora = { agora } }
            var tentativas = 0
            fun rodada(minutos: Long, avisado: Int, esperados: Int) {
                agora = agora.plusSeconds(minutos * 60)
                whenever(odbc.consultar(any(), any(), any())).thenReturn(linha(avisado = avisado))
                job.executar()
                verify(banco, times(++tentativas)).getBoletosBy("4", "10", OrigemBoletoEnum.adiantamento, true)
                verify(avisos, times(esperados)).registrar(eq(7), eq(TipoEventoContrato.PIX_BOLETO_REVISAR), any(), anyOrNull(),
                    org.mockito.kotlin.argThat { contains("não foi possível pedir ao BankPlus o cancelamento") },
                    anyOrNull(), anyOrNull(), anyOrNull(), eq("PIX_BOLETO_REVISAR-10-1"), eq(true))
            }
            rodada(0, avisado = 0, esperados = 0)
            rodada(359, avisado = 0, esperados = 0)
            rodada(1, avisado = 0, esperados = 1)
            rodada(5, avisado = 1, esperados = 1)
            rodada(400, avisado = 1, esperados = 1)
            org.mockito.kotlin.verifyNoMoreInteractions(avisos)
        }
    }

    @Test
    fun `boleto aguardando cancelamento nao recebe outro pedido, e avisa uma vez seis horas depois do primeiro`() {
        var agora = java.time.Instant.parse("2026-12-29T10:00:00Z")
        whenever(bankPlus.getBoletosBy("4", "10", OrigemBoletoEnum.adiantamento, true)).thenReturn(listOf(daParcela))
        fun rodada(em: BoletoAposPixSchedule, minutos: Long, resposta: QueryResponse, pedidos: Int, avisos: Int) {
            agora = agora.plusSeconds(minutos * 60)
            whenever(odbc.consultar(any(), any(), any())).thenReturn(resposta)
            em.executar()
            verify(bankPlus, times(pedidos)).cancelarBoleto(any(), any())
            verify(historico, times(avisos)).registrar(eq(7), eq(TipoEventoContrato.PIX_BOLETO_REVISAR), any(), anyOrNull(), any(),
                anyOrNull(), anyOrNull(), anyOrNull(), eq("PIX_BOLETO_REVISAR-10-1"), eq(true))
        }
        job.agora = { agora }
        rodada(job, 0, linha(), pedidos = 1, avisos = 0)
        rodada(job, 5, linha(aguardando = 1), pedidos = 1, avisos = 0)
        rodada(job, 354, linha(aguardando = 1), pedidos = 1, avisos = 0)
        rodada(job, 1, linha(aguardando = 1), pedidos = 1, avisos = 1)
        rodada(job, 400, linha(aguardando = 1, avisado = 1), pedidos = 1, avisos = 1)
        rodada(job, 5, linha(avisado = 1), pedidos = 2, avisos = 1)
        rodada(job, 5, QueryResponse(), pedidos = 2, avisos = 1)

        // depois de um reinicio a contagem comeca de novo, sem pedir nada
        val reiniciado = BoletoAposPixSchedule(odbc, bankPlus, travaLocal(), historico).also { it.agora = { agora } }
        rodada(reiniciado, 0, linha(aguardando = 1), pedidos = 2, avisos = 1)
        rodada(reiniciado, 359, linha(aguardando = 1), pedidos = 2, avisos = 1)
        rodada(reiniciado, 1, linha(aguardando = 1), pedidos = 2, avisos = 2)
    }

    @Test
    fun `boleto resolvido entre a selecao e a trava nao e tocado`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(linha(), QueryResponse())
        job.executar()
        verify(bankPlus, never()).cancelarBoleto(any(), any())
        verifyNoInteractions(historico)
    }
}
