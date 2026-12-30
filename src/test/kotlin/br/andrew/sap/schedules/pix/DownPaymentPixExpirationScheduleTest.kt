package br.andrew.sap.schedules.pix

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.dto.InstallmentPixConsulta
import br.andrew.sap.model.dto.PixConsultaIncompativelException
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.DownPaymentService.AdiantamentoPixElegivel
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService.Resultado
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class DownPaymentPixExpirationScheduleTest {
    private val adiantamentos = mock<DownPaymentService>()
    private val banco = mock<PixPaymentVerificationService>()
    private val job = DownPaymentPixExpirationSchedule(adiantamentos, banco, ConsultaFinalPix(banco), travaLocal())
    private val candidato = AdiantamentoPixElegivel(10, 20)

    @Test
    fun `reverte um adiantamento sem referencia somente apos reconfirmar a elegibilidade`() {
        preparar("")
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(10))).thenReturn(listOf(candidato))
        job.execute()
        verify(adiantamentos).estornarPorDevolucao(any(), eq("Estorno automático de adiantamento PIX sem referência."))
        verifyNoInteractions(banco)
    }

    @Test
    fun `nao reverte quando passou a ter pagamento ou saque`() {
        preparar("")
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(10))).thenReturn(emptyList())
        job.execute()
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
        verifyNoInteractions(banco)
    }

    @Test
    fun `adiantamento vinculado a venda futura permanece aberto`() {
        preparar(""","U_venda_futura":25""")
        job.execute()
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
        verifyNoInteractions(banco)
    }

    @Test
    fun `referencia registrada no cabecalho bloqueia devolucao automatica`() {
        preparar(""","Comments":"[PIX-REF:ref-teste] Origem do PIX" """)
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(10))).thenReturn(listOf(candidato))
        job.execute()
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
        verifyNoInteractions(banco)
    }

    @Test
    fun `vencido com referencia tambem precisa passar pela verificacao financeira`() {
        preparar("")
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(0))).thenReturn(emptyList())
        whenever(adiantamentos.getPixsVencidos(any())).thenReturn(
            listOf(InstallmentPixConsulta(10, 1, documentoBase = 20, tipoDocumentoBase = 17))
        )
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(false), eq(10))).thenReturn(emptyList())
        job.execute()
        verify(adiantamentos).getPixsElegiveisEstorno(any(), eq(false), eq(10))
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
        verifyNoInteractions(banco)
    }

    @Test
    fun `vencido que nao pode ser estornado ainda recebe a ultima consulta ao banco, uma vez`() {
        fun parcela(estado: String) = ""","DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-1",
            "U_pix_consultar_ate":"2026-12-28T01:00:00-04:00","U_pix_consulta_final":"$estado"}]"""
        preparar(parcela("P"))
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(0))).thenReturn(emptyList())
        whenever(adiantamentos.getPixsVencidos(any())).thenReturn(
            listOf(InstallmentPixConsulta(10, 1, documentoBase = 20, tipoDocumentoBase = 17)))
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(false), eq(10))).thenReturn(emptyList())
        val consulta = PixPaymentVerificationService.Consulta(Transaction("tx").also { it.paid = true }, mock())
        whenever(banco.consultar(any(), any())).thenReturn(consulta)
        whenever(banco.baixarSePago(any(), any(), eq(consulta))).thenReturn(Resultado.CONCILIACAO_MANUAL)
        val estados = mutableListOf<String?>()
        whenever(adiantamentos.updatePixInstallments(eq(10), any())).thenAnswer {
            estados += it.getArgument<List<Installment>>(1).single().U_pix_consulta_final
            Unit
        }

        job.execute()
        assertEquals(listOf("1", "M"), estados)

        responder(parcela("M"))
        job.execute()
        verify(banco, times(1)).consultar(any(), any())
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
    }

    @Test
    fun `vencido sem pagamento e estornado, e pago fica para conciliacao`() {
        val parcela = ""","DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-1",
            "U_pix_consultar_ate":"2026-12-28T01:00:00-04:00"}]"""
        preparar(parcela)
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(0))).thenReturn(emptyList())
        whenever(adiantamentos.getPixsVencidos(any())).thenReturn(
            listOf(InstallmentPixConsulta(10, 1, documentoBase = 20, tipoDocumentoBase = 17)))
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(false), eq(10))).thenReturn(listOf(candidato))
        whenever(banco.consultar(any(), any())).thenReturn(PixPaymentVerificationService.Consulta(Transaction("tx"), mock()))
        whenever(banco.baixarSePago(any(), any(), any())).thenReturn(Resultado.CONCILIACAO_MANUAL, Resultado.SEM_PAGAMENTO)

        job.execute()
        verify(adiantamentos).updatePixInstallments(eq(10), any())
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())

        job.execute()
        verify(adiantamentos).estornarPorDevolucao(any(), any())
    }

    @Test
    fun `consulta de vencidos antiga bloqueia a rodada antes de qualquer estorno`() {
        whenever(adiantamentos.getPixsVencidos(any())).thenThrow(
            PixConsultaIncompativelException("down-payment-installment-pix-expirado.sql", listOf("PixDocTypeBase"))
        )
        job.execute()
        verify(adiantamentos, never()).getPixsElegiveisEstorno(any(), any(), any())
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
        verifyNoInteractions(banco)
    }

    private fun preparar(extra: String) {
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(0))).thenReturn(listOf(candidato))
        whenever(adiantamentos.getPixsVencidos(any())).thenReturn(emptyList())
        responder(extra)
    }

    private fun responder(extra: String) {
        whenever(adiantamentos.getById(10)).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"TEST","DocEntry":10,"BPL_IDAssignedToInvoice":"1",
                "DocumentStatus":"bost_Open","U_TX_DocTypeRef":17,"U_TX_DocEntryRef":20,"U_pix_expira_em":"2026-12-28T01:00:00-04:00"$extra}""")))
    }

    @Test
    fun `recebido a mao na nota sai da rotina, registra uma vez e volta se o recebimento for cancelado`() {
        fun parcela(registro: String?) = ""","DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-1",
            "U_pix_consultar_ate":"2026-12-28T01:00:00-04:00"${registro?.let { ""","U_pix_conciliacao":"$it" """ }.orEmpty()}}]"""
        preparar(parcela(null))
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(0))).thenReturn(emptyList())
        whenever(adiantamentos.getPixsVencidos(any())).thenReturn(
            listOf(InstallmentPixConsulta(10, 1, documentoBase = 20, tipoDocumentoBase = 17)))
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(false), eq(10))).thenReturn(listOf(candidato))
        val gravadas = mutableListOf<Pair<String?, String?>>()
        whenever(adiantamentos.updatePixInstallments(eq(10), any())).thenAnswer {
            it.getArgument<List<Installment>>(1).single().let { p -> gravadas += p.U_pix_conciliacao to p.U_pix_consulta_final }
            responder(parcela(gravadas.last().first))
        }
        whenever(banco.recebimentoManual(any())).thenReturn("66913")

        repeat(3) { job.execute() }
        assertEquals(listOf("[RECEBIDO-A-MAO] Recebimento 66913 feito à mão na nota do pedido, no mesmo valor. Fora da rotina do PIX." to null), gravadas)
        verify(banco, never()).consultar(any(), any())
        verify(banco, never()).baixarSePago(any(), any(), any())
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())

        whenever(banco.recebimentoManual(any())).thenReturn(null)
        whenever(banco.consultar(any(), any())).thenReturn(PixPaymentVerificationService.Consulta(Transaction("tx"), mock()))
        whenever(banco.baixarSePago(any(), any(), any())).thenReturn(Resultado.SEM_PAGAMENTO)
        job.execute()
        assertEquals("A condição de recebido à mão deixou de valer. O PIX voltou para a rotina.", gravadas.last().first)
        assertEquals(2, gravadas.size)
        verify(adiantamentos).estornarPorDevolucao(any(), any())
    }

    @Test
    fun `parcela ja em conciliacao manual guarda o motivo do financeiro com o recebimento valendo ou cancelado`() {
        preparar(""","DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-1","U_pix_consulta_final":"M",
            "U_pix_conciliacao":"PIX pago acima do saldo: recebido 100,00, saldo 82,00.","U_pix_consultar_ate":"2026-12-28T01:00:00-04:00"}]""")
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(0))).thenReturn(emptyList())
        whenever(adiantamentos.getPixsVencidos(any())).thenReturn(
            listOf(InstallmentPixConsulta(10, 1, documentoBase = 20, tipoDocumentoBase = 17)))
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(false), eq(10))).thenReturn(listOf(candidato))
        listOf("66913", null).forEach {
            whenever(banco.recebimentoManual(any())).thenReturn(it)
            job.execute()
        }
        verify(adiantamentos, never()).updatePixInstallments(any(), any())
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
    }

    @Test
    fun `leitura antiga do SAP nao apaga o motivo da parcela que ja esta em conciliacao manual`() {
        preparar(""","DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-1",
            "U_pix_consultar_ate":"2026-12-28T01:00:00-04:00"}]""")
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(0))).thenReturn(emptyList())
        whenever(adiantamentos.getPixsVencidos(any())).thenReturn(
            listOf(InstallmentPixConsulta(10, 1, documentoBase = 20, tipoDocumentoBase = 17)))
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(false), eq(10))).thenReturn(listOf(candidato))
        whenever(banco.recebimentoManual(any())).thenReturn("66913")
        whenever(banco.emConciliacaoManual(10, 1)).thenReturn(true)
        job.execute()
        verify(adiantamentos, never()).updatePixInstallments(any(), any())
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
    }

    @Test
    fun `sem conseguir ler o recebimento feito a mao nada e consultado nem devolvido`() {
        preparar(""","DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-1",
            "U_pix_consultar_ate":"2026-12-28T01:00:00-04:00"}]""")
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(true), eq(0))).thenReturn(emptyList())
        whenever(adiantamentos.getPixsVencidos(any())).thenReturn(
            listOf(InstallmentPixConsulta(10, 1, documentoBase = 20, tipoDocumentoBase = 17)))
        whenever(adiantamentos.getPixsElegiveisEstorno(any(), eq(false), eq(10))).thenReturn(listOf(candidato))
        whenever(banco.recebimentoManual(any())).thenThrow(IllegalStateException("sap-odbc fora do ar"))
        job.execute()
        verify(banco, never()).consultar(any(), any())
        verify(adiantamentos, never()).estornarPorDevolucao(any(), any())
    }
}
