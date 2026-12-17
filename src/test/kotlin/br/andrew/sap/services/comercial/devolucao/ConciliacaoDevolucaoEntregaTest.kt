package br.andrew.sap.services.comercial.devolucao

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

class ConciliacaoDevolucaoEntregaTest {

    private fun deb(origem: String, trans: Int, valor: String) =
        PartidaAberta(origem, 1, trans, 0, "C1", BigDecimal(valor), BigDecimal.ZERO)
    private fun cred(trans: Int, valor: String) =
        PartidaAberta("VFET", 1, trans, 0, "C1", BigDecimal.ZERO, BigDecimal(valor))

    @Test
    fun `devolucao parcial - saldo da nota mais VFDV contra o VFET (contrato 658)`() {
        val r = ConciliacaoDevolucaoEntrega.montar(listOf(
            deb("NF", 270040, "9617.60"), deb("VFDV", 1549985, "12623.10"), cred(1525641, "22240.70")))!!
        val linhas = r.internalReconciliationOpenTransRows!!
        assertEquals(3, linhas.size)
        assertEquals(9617.60, linhas.single { it.transId == 270040 }.reconcileAmount)
        assertEquals("codDebit", linhas.single { it.transId == 1549985 }.creditOrDebit)
        assertEquals("codCredit", linhas.single { it.transId == 1525641 }.creditOrDebit)
        assertEquals("coaCard", r.cardOrAccount)
    }

    @Test
    fun `devolucao total - nota zerada sobra VFDV contra VFET`() {
        val r = ConciliacaoDevolucaoEntrega.montar(listOf(deb("VFDV", 2, "500.00"), cred(3, "500.00")))!!
        assertEquals(2, r.internalReconciliationOpenTransRows!!.size)
    }

    @Test
    fun `segunda devolucao inclui o VFDV anterior reaberto`() {
        val r = ConciliacaoDevolucaoEntrega.montar(listOf(
            deb("NF", 1, "300.00"), deb("VFDV", 2, "100.00"), deb("VFDV", 4, "100.00"), cred(3, "500.00")))!!
        assertEquals(4, r.internalReconciliationOpenTransRows!!.size)
    }

    @Test
    fun `diferenca entre debitos e credito para para analise`() {
        val e = assertThrows<IllegalStateException> {
            ConciliacaoDevolucaoEntrega.montar(listOf(deb("NF", 1, "300.00"), cred(3, "500.00")))
        }
        assertTrue(e.message!!.contains("analise manual"))
    }

    @Test
    fun `partida do lado errado para`() {
        assertThrows<IllegalStateException> {
            ConciliacaoDevolucaoEntrega.montar(listOf(
                PartidaAberta("NF", 1, 1, 0, "C1", BigDecimal.ZERO, BigDecimal("10")), cred(3, "10")))
        }
    }

    @Test
    fun `nada em aberto nao concilia`() {
        assertNull(ConciliacaoDevolucaoEntrega.montar(listOf()))
    }

    @Test
    fun `consulta usa saldo atual e a conta controle da nota`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/devolucao-entrega-partidas-abertas.sql"))
        assertTrue(sql.contains("\"BalDueDeb\""))
        assertTrue(sql.contains("linha.\"Account\" = nota.\"CtlAccount\""))
        assertTrue(sql.contains("base.\"BaseEntry\" = nota.\"DocEntry\""))
        assertTrue(sql.contains("estorno.\"TransCode\" = 'VFDV'"))
        assertTrue(!sql.contains("/*"))
    }

    private fun nf(linha: Int, valor: String) = PartidaAberta("NF", 270040, 777, linha, "C1", BigDecimal(valor), BigDecimal.ZERO)
    private fun orin(valor: String) = PartidaAberta("ORIN", 351225, 888, 0, "C1", BigDecimal.ZERO, BigDecimal(valor))

    @Test
    fun `nota x devolucao nao conciliada pelo SAP - devolucao parcial usa o credito em aberto, nao o total da nota`() {
        val r = ConciliacaoNotaDevolucao.montar(listOf(nf(0, "22240.70"), orin("12623.10")))!!
        val linhas = r.internalReconciliationOpenTransRows!!
        assertEquals(12623.10, linhas.single { it.transId == 777 }.reconcileAmount)
        assertEquals(12623.10, linhas.single { it.transId == 888 }.reconcileAmount)
    }

    @Test
    fun `nota x segunda devolucao usa o saldo que sobrou na nota, repartido nas parcelas`() {
        val r = ConciliacaoNotaDevolucao.montar(listOf(nf(0, "100.00"), nf(1, "500.00"), orin("300.00")))!!
        val debitos = r.internalReconciliationOpenTransRows!!.filter { it.transId == 777 }
        assertEquals(listOf(100.0, 200.0), debitos.sortedBy { it.transRowId }.map { it.reconcileAmount })
    }

    @Test
    fun `nota x devolucao ja fechada nao concilia, e nota com saldo menor que a devolucao para`() {
        assertNull(ConciliacaoNotaDevolucao.montar(listOf(nf(0, "100.00"))))
        assertThrows<IllegalStateException> { ConciliacaoNotaDevolucao.montar(listOf(nf(0, "100.00"), orin("300.00"))) }
        assertThrows<IllegalStateException> {
            ConciliacaoNotaDevolucao.montar(listOf(nf(0, "100.00"), PartidaAberta("ORIN", 1, 888, 0, "C1", BigDecimal.ONE, BigDecimal.ONE)))
        }
    }
}
