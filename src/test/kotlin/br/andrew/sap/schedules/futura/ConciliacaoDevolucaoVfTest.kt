package br.andrew.sap.schedules.futura

import br.andrew.sap.model.sap.comercial.InternalReconciliations
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class ConciliacaoDevolucaoVfTest {
    private val ctrl = "2.1.2.001.00004"
    private val cli = "1.1.2.001.00001"
    private fun bd(v: String) = BigDecimal(v)

    private val nf = LancamentoAbertoVf("NF", 1525626, 0, "CLI", cli, bd("9617.60"), bd("0"))
    private val vfetCli = LancamentoAbertoVf("VFET", 1525641, 0, "CLI", cli, bd("0"), bd("22240.70"))
    private val vfetCtrl = LancamentoAbertoVf("VFET", 1525641, 1, "CLI", ctrl, bd("22240.70"), bd("0"))
    private val vfdvCli = LancamentoAbertoVf("VFDV", 1549985, 0, "CLI", cli, bd("12623.10"), bd("0"))
    private val vfdvCtrl = LancamentoAbertoVf("VFDV", 1549985, 1, "CLI", ctrl, bd("0"), bd("12623.10"))

    private fun InternalReconciliations.valores(tipo: String) =
        internalReconciliationOpenTransRows!!.filter { it.creditOrDebit == tipo }.map { it.reconcileAmount }

    @Test
    fun `devolucao parcial gera os dois ramos`() {
        val r = ConciliacaoDevolucaoVf.montar(listOf(nf, vfetCli, vfetCtrl, vfdvCli, vfdvCtrl), ctrl)
        assertEquals(2, r.size)
        assertEquals(listOf(12623.10, 9617.60), r[0].valores("codDebit"))
        assertEquals(listOf(22240.70), r[0].valores("codCredit"))
        assertEquals(listOf(12623.10), r[1].valores("codDebit"))
        assertEquals(listOf(12623.10), r[1].valores("codCredit"))
    }

    @Test
    fun `devolucao total concilia so VFDV com VFET`() {
        val total = vfdvCli.copy(BalDueDeb = bd("22240.70"))
        val totalCtrl = vfdvCtrl.copy(BalDueCred = bd("22240.70"))
        val r = ConciliacaoDevolucaoVf.montar(listOf(vfetCli, vfetCtrl, total, totalCtrl), ctrl)
        assertEquals(2, r.size)
        r.forEach {
            assertEquals(listOf(22240.70), it.valores("codDebit"))
            assertEquals(listOf(22240.70), it.valores("codCredit"))
        }
    }

    @Test
    fun `sem saldo aberto nao gera nada`() {
        assertTrue(ConciliacaoDevolucaoVf.montar(listOf(), ctrl).isEmpty())
    }

    @Test
    fun `so VFET sem VFDV nao gera nada`() {
        assertTrue(ConciliacaoDevolucaoVf.montar(listOf(vfetCli, vfetCtrl), ctrl).isEmpty())
        // NF aberta sem VFDV: ramo cliente existe (NF x VFET), controle nao.
        val r = ConciliacaoDevolucaoVf.montar(listOf(nf, vfetCli, vfetCtrl), ctrl)
        assertEquals(1, r.size)
        assertEquals(listOf(9617.60), r[0].valores("codDebit"))
    }

    @Test
    fun `saldoVfet e notaAberta`() {
        val ctx = listOf(nf, vfetCli, vfetCtrl, vfdvCli, vfdvCtrl)
        assertEquals(bd("22240.70"), ConciliacaoDevolucaoVf.saldoVfet(ctx, ctrl, 1525641))
        assertTrue(ConciliacaoDevolucaoVf.notaAberta(ctx))
        val acertado = listOf(vfetCtrl.copy(BalDueDeb = bd("9617.60")))
        assertEquals(bd("9617.60"), ConciliacaoDevolucaoVf.saldoVfet(acertado, ctrl, 1525641))
        assertFalse(ConciliacaoDevolucaoVf.notaAberta(acertado))
    }

    private val pendente = LancamentoAbertoVf("DEV_PENDENTE", 351225, 0, "CLI", "", bd("0"), bd("0"))

    @Test
    fun `apropriacao espera devolucao pendente mesmo com NF fechada e VFET cheio`() {
        // janela (a): devolucao total fechou a NF, VFDV ainda nao lancado
        val janelaA = listOf(vfetCli, vfetCtrl, pendente)
        assertTrue(ConciliacaoDevolucaoVf.bloqueioApropriacao(janelaA, ctrl, 1525641) != null)
        // janela (b): ramo cliente gravado, ramo controle falhou; devolucao segue pendente
        val janelaB = listOf(vfetCtrl, vfdvCtrl, pendente)
        assertTrue(ConciliacaoDevolucaoVf.bloqueioApropriacao(janelaB, ctrl, 1525641) != null)
        // sem pendencia, sem devolucao: pode apropriar
        assertEquals(null, ConciliacaoDevolucaoVf.bloqueioApropriacao(listOf(vfetCli, vfetCtrl), ctrl, 1525641))
    }

    @Test
    fun `saldo e linhas vem so do VFET processado e mais de um VFET aberto bloqueia`() {
        val outro = vfetCtrl.copy(TransId = 777, BalDueDeb = bd("500.00"))
        assertEquals(bd("22240.70"), ConciliacaoDevolucaoVf.saldoVfet(listOf(vfetCtrl, outro), ctrl, 1525641))
        assertEquals(mapOf(1 to bd("22240.70")), ConciliacaoDevolucaoVf.saldoPorLinha(listOf(vfetCtrl, outro), ctrl, 1525641))
        assertTrue(ConciliacaoDevolucaoVf.bloqueioApropriacao(listOf(vfetCtrl, outro), ctrl, 1525641) != null)
    }

    @Test
    fun `VFDV aberto bloqueia apropriacao mesmo com NF fechada e sem pendencia`() {
        val linhas = listOf(vfetCli, vfetCtrl, vfdvCli, vfdvCtrl)
        assertTrue(ConciliacaoDevolucaoVf.bloqueioApropriacao(linhas, ctrl, 1525641) != null)
    }

    @Test
    fun `ramo cliente com mais de uma conta lanca excecao e pendente nao entra no calculo`() {
        val outraConta = vfdvCli.copy(Account = "1.1.2.001.00099")
        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            ConciliacaoDevolucaoVf.montar(listOf(nf, vfetCli, vfetCtrl, outraConta, vfdvCtrl), ctrl)
        }
        // pendente sozinho nao cria conta extra no ramo cliente
        assertEquals(2, ConciliacaoDevolucaoVf.montar(listOf(nf, vfetCli, vfetCtrl, vfdvCli, vfdvCtrl, pendente), ctrl).size)
    }

    @Test
    fun `NF ambigua bloqueia apropriacao e nao entra na montagem`() {
        val amb = LancamentoAbertoVf("NF_AMBIGUA", 1, 0, "CLI", "", bd("0"), bd("0"))
        assertTrue(ConciliacaoDevolucaoVf.bloqueioApropriacao(listOf(vfetCli, vfetCtrl, amb), ctrl, 1525641) != null)
        assertTrue(ConciliacaoDevolucaoVf.montar(listOf(vfetCli, vfetCtrl, amb), ctrl).isEmpty())
    }
}
