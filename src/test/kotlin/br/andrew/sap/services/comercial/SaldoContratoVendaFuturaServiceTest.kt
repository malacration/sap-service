package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.futura.ItemRetirada
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.comercial.troca.ReservasRetiradaVendaFutura
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

class SaldoContratoVendaFuturaServiceTest {
    private val odbc = mock<OdbcClient>()
    private val status = mock<StatusContratoVendaFuturaService>()
    private val reservas = mock<ReservasRetiradaVendaFutura>()
    private val service = SaldoContratoVendaFuturaService(odbc, status, reservas)

    private fun contrato(situacao: Status = Status.aberto) =
        Contrato(10, "C1", mutableListOf(Item("A", "A", 10.0, 400.0, 10.0, 0.0, 1.0, "UN").also { it.LineId = 0 }), 1, "Cliente", 1)
            .also { it.DocEntry = 1; it.U_status = situacao }

    private fun saldo(entregue: String, reservado: String = "0") {
        val linha = mapOf("Item" to "A", "Contratado" to "400", "Entregue" to entregue, "Reservado" to reservado)
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(linha)))
    }

    private fun retirar(quantidade: Double, linha: Int = 0) = service.validarRetirada(contrato(), listOf(ItemRetirada("A", quantidade, linha)))

    @Test
    fun `retirada ate o disponivel passa e acima dele e recusada`() {
        saldo("52")
        retirar(348.0)
        val erro = assertThrows<PedidoRecusadoException> { retirar(380.0) }
        assertTrue("disponível 348" in erro.message!!, erro.message)
    }

    @Test
    fun `tudo entregue so quando nada falta, e nunca sem itens lidos`() {
        saldo("399")
        assertFalse(service.tudoEntregue(1))
        listOf("400", "401").forEach { saldo(it); assertTrue(service.tudoEntregue(1), it) }
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf()))
        assertFalse(service.tudoEntregue(1))
    }

    @Test
    fun `quantidade negativa, zero, NaN, linha repetida ou de fora do contrato e recusada`() {
        saldo("0")
        listOf(-5.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY).forEach { q -> assertThrows<PedidoRecusadoException> { retirar(q) } }
        assertThrows<PedidoRecusadoException> { retirar(1.0, linha = 7) }
        assertThrows<PedidoRecusadoException> { service.validarRetirada(contrato(), listOf()) }
        assertThrows<PedidoRecusadoException> {
            service.validarRetirada(contrato(), listOf(ItemRetirada("A", 1.0, 0), ItemRetirada("A", 1.0, 0)))
        }
    }

    @Test
    fun `venda por rota geral respeita o saldo livre do item, e a aprovacao nao conta a propria autorizacao`() {
        saldo("52", reservado = "300")
        whenever(reservas.emAutorizacao(1)).thenReturn(mapOf("A" to BigDecimal("40")))
        service.exigirSaldo(1, mapOf("A" to BigDecimal("8")))
        service.exigirSaldo(1, emptyMap())
        val erro = assertThrows<SituacaoRecusadaException> { service.exigirSaldo(1, mapOf("A" to BigDecimal("8.5"))) }
        assertEquals("O contrato 1 não tem saldo para 8,5 de A: saldo livre 8.", erro.message)
        service.exigirSaldo(1, mapOf("A" to BigDecimal("48")), aprovando = true)
        assertThrows<SituacaoRecusadaException> { service.exigirSaldo(1, mapOf("A" to BigDecimal("49")), aprovando = true) }
        assertTrue("não pertence" in assertThrows<SituacaoRecusadaException> { service.exigirSaldo(1, mapOf("B" to BigDecimal.ONE)) }.message!!)
    }

    @Test
    fun `retirada pendente em cotacao, pedido ou autorizacao reserva a quantidade`() {
        saldo("52", reservado = "300")
        whenever(reservas.emAutorizacao(1)).thenReturn(mapOf("A" to BigDecimal("40")))
        retirar(8.0)
        val erro = assertThrows<PedidoRecusadoException> { retirar(9.0) }
        assertTrue("já em outra retirada 340" in erro.message!!, erro.message)
    }

    @Test
    fun `concluido ou entregue com saldo volta para aberto`() {
        saldo("397")
        listOf(Status.concluido, Status.entregue).forEach { anterior ->
            val c = contrato(anterior)
            service.exigirAtivo(c) {}
            assertEquals(Status.aberto, c.U_status)
            verify(status).atualizar(eq(1), eq(Status.aberto), eq(anterior), anyOrNull(), any())
        }
    }

    @Test
    fun `contrato com saldo e status mantido conserva o status`() {
        saldo("397")
        whenever(status.mantido(1)).thenReturn(true)
        listOf(Status.concluido, Status.entregue).forEach { anterior ->
            val c = contrato(anterior)
            assertFalse(service.deveReabrir(c))
            service.exigirAtivo(c) { error("Não deve tentar gravar a reabertura") }
            assertEquals(anterior, c.U_status)
        }
        verify(status, never()).atualizar(any(), any(), any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `cancelado e concluido sem saldo sao so leitura, entregue sem saldo ainda aceita o financeiro`() {
        saldo("400")
        assertThrows<SituacaoRecusadaException> { service.exigirAtivo(contrato(Status.cancelado)) {} }
        assertThrows<SituacaoRecusadaException> { service.exigirAtivo(contrato(Status.concluido)) {} }
        service.exigirAtivo(contrato(Status.entregue)) {}
        verify(status, never()).atualizar(any(), any(), any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `entrega acima do contratado nao reabre`() {
        saldo("410")
        assertEquals(false, service.temSaldo(1))
    }

    @Test
    fun `saldo sem valor ou sem o item e falha tecnica, nao recusa`() {
        val linha = mapOf("Item" to "A", "Contratado" to "400", "Entregue" to null, "Reservado" to "0")
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(linha)))
        assertFalse(assertThrows<IllegalArgumentException> { retirar(1.0) } is RecusaNegocio)
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf()))
        assertFalse(assertThrows<IllegalStateException> { retirar(1.0) } is RecusaNegocio)
    }

    @Test
    fun `saldo e candidatos a reabrir contam a nota que voltou como a revisao de status`() {
        fun sql(nome: String) = Files.readString(Path.of("src/main/resources/odbc/$nome.sql")).replace(Regex("\\s+"), " ")
        fun voltou(sql: String) = Regex("CASE WHEN n\\.\"U_vf_estornada\" = 1 .*? AS \"Voltou\"").find(sql)?.value
        val revisao = requireNotNull(voltou(sql("contratos-status-revisao")))
        assertTrue("b.\"BaseType\" = 13 AND b.\"BaseEntry\" = n.\"DocEntry\" AND d.\"CANCELED\" = 'N'" in revisao)
        listOf("saldo-itens-contrato", "contratos-com-saldo").forEach { nome ->
            assertEquals(revisao, voltou(sql(nome)), nome)
            assertTrue("SUM(\"Notas\") - LEAST(SUM(\"Devolvido\"), SUM(\"Voltou\"))" in sql(nome), nome)
        }
        // a terceira forma de voltar chega ao Contrato.entregueLiquido por esta consulta: tem que ser a mesma condicao
        val semBase = requireNotNull(Regex("OR (EXISTS \\( SELECT 1 FROM \"ITR1\" a .*? IN \\(13, 203\\)\\) \\)) THEN").find(revisao)).groupValues[1]
        assertTrue(sql("notas-devolvidas-sem-base").trim().endsWith("n.\"CANCELED\" = 'N' AND $semBase"))
        assertTrue("d.\"U_venda_futura\" = n.\"U_venda_futura\"" in semBase && "o.\"Canceled\" = 'N'" in semBase)
        // a correcao da situacao do contrato: a mesma conta inteira (documentos, limite e soma), so que de um contrato
        fun conta(nome: String) = requireNotNull(Regex("movimentos AS \\(.*?\\), entregue AS \\(.*?\\), itens").find(sql(nome)), { nome }).value
            .replace("INNER JOIN candidatos c ON c.\"DocEntry\" = n.\"U_venda_futura\" ", "").replace("n.\"U_venda_futura\" = :contrato AND ", "")
        assertEquals(conta("contratos-status-revisao"), conta("correcao-pendencias-entregas"))
        assertTrue(revisao in conta("correcao-pendencias-entregas"))
        // so a marca diz o que e entrega; os numeros sao conferidos em EntregasComSaqueDiretoTest e src/test/python
        listOf("saldo-itens-contrato", "contratos-com-saldo", "contratos-status-revisao", "correcao-pendencias-entregas", "devolvido-por-nota")
            .forEach { assertTrue(Regex("n\\.\"CANCELED\" = 'N' AND n\\.\"U_entrega_vf\" = '1' (AND|UNION|GROUP)").containsMatchIn(sql(it)), it) }
    }
}
