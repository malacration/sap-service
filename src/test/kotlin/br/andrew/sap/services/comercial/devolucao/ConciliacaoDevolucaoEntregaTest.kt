package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.model.sap.comercial.InternalReconciliations
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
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
        assertTrue(e.message!!.contains("análise manual"))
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

    private val controle = "1.1.2.001.00001"
    private val redutora = "2.1.2.001.00004"
    private fun linha(trans: Int, linha: Int, conta: String, debito: String, credito: String): Map<String, Any?> = mapOf(
        "TransId" to trans, "Linha" to linha, "Conta" to conta, "ShortName" to "C1", "Debito" to debito, "Credito" to credito)
    /** NF 68403: VFET 1385188 e o VFDV novo, 3.000,00 nas duas contas. */
    private val doCliente = listOf(linha(1385188, 0, controle, "0", "3000.00"), linha(99, 1, controle, "3000.00", "0"))
    private val daRedutora = listOf(linha(1385188, 1, redutora, "3000.00", "0"), linha(99, 0, redutora, "0", "3000.00"))

    private fun estorno(vararg leituras: List<Map<String, Any?>>): Pair<ConciliacaoDevolucaoEntregaService, InternalReconciliationsService> {
        val odbc = mock<OdbcClient>(); val reconciliacoes = mock<InternalReconciliationsService>()
        val fila = leituras.toMutableList()
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { val r = fila.removeAt(0); QueryResponse(rows = r) }
        return ConciliacaoDevolucaoEntregaService(odbc, reconciliacoes) to reconciliacoes
    }

    private fun gravadas(reconciliacoes: InternalReconciliationsService, vezes: Int) =
        argumentCaptor<InternalReconciliations>().also { verify(reconciliacoes, times(vezes)).save(it.capture()) }.allValues
            .map { r -> r.internalReconciliationOpenTransRows!!.associate { it.transId to Triple(it.transRowId, it.creditOrDebit, it.reconcileAmount) } }

    @Test
    fun `estorno da devolucao vinculada fecha a conta controle e a redutora`() {
        val (servico, reconciliacoes) = estorno(doCliente + daRedutora, listOf())
        servico.conciliarEstorno(152912, 1385188, 99)
        assertEquals(listOf(
            mapOf(1385188 to Triple(0, "codCredit", 3000.0), 99 to Triple(1, "codDebit", 3000.0)),
            mapOf(99 to Triple(0, "codCredit", 3000.0), 1385188 to Triple(1, "codDebit", 3000.0)),
        ), gravadas(reconciliacoes, 2))
    }

    @Test
    fun `nova tentativa concilia so a conta que ficou em aberto, e nada quando as duas estao fechadas`() {
        val (servico, reconciliacoes) = estorno(doCliente, listOf())
        servico.conciliarEstorno(152912, 1385188, 99)
        assertEquals(setOf(1385188, 99), gravadas(reconciliacoes, 1).single().keys)
        val (fechado, nenhuma) = estorno(listOf())
        fechado.conciliarEstorno(152912, 1385188, 99)
        verify(nenhuma, never()).save(any<InternalReconciliations>())
    }

    @Test
    fun `estorno que nao fecha uma das contas nao concilia nenhuma`() {
        val (servico, reconciliacoes) = estorno(daRedutora + doCliente.take(1))
        val e = assertThrows<IllegalStateException> { servico.conciliarEstorno(152912, 1385188, 99) }
        assertTrue(controle in e.message!!, e.message)
        verify(reconciliacoes, never()).save(any<InternalReconciliations>())
    }

    @Test
    fun `partida que continua aberta depois de gravar e erro`() {
        val (servico, _) = estorno(doCliente + daRedutora, doCliente)
        assertThrows<IllegalStateException> { servico.conciliarEstorno(152912, 1385188, 99) }
    }

    @Test
    fun `centavo devolvido a mais fica em aberto na devolucao, a favor do cliente`() {
        val linhas = ConciliacaoNotaDevolucao.montar(listOf(nf(0, "2776.66"), orin("2776.67")))!!.internalReconciliationOpenTransRows!!
        assertEquals(listOf(2776.66, 2776.66), linhas.map { it.reconcileAmount })
        assertNull(ConciliacaoNotaDevolucao.montar(listOf(orin("0.01"))))
        assertThrows<IllegalStateException> { ConciliacaoNotaDevolucao.montar(listOf(orin("0.11"))) }
    }
}
