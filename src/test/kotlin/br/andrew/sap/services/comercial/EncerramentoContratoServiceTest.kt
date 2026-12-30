package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.comercial.operacao.OperacaoParcialException
import br.andrew.sap.services.comercial.troca.ReservasRetiradaVendaFutura
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.security.liberacao.Solicitante
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.domain.PageImpl
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal

class EncerramentoContratoServiceTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val classificacao = mock<AdiantamentoContratoService>()
    private val devolucao = mock<DevolucaoAdiantamentoService>()
    private val invoices = mock<InvoiceService>()
    private val pedidos = mock<OrdersService>()
    private val reservas = mock<ReservasRetiradaVendaFutura>()
    private val saldo = mock<SaldoContratoVendaFuturaService>()
    private val odbc = mock<OdbcClient>()
    private val decisao = mock<BloqueioDecisaoContrato>()
    private val integridade = IntegridadeContratoVendaFutura(odbc, classificacao, "2.1.2.001.00004", BigDecimal("1.00"))
    private val service = EncerramentoContratoService(contratos, classificacao, devolucao, invoices, pedidos, reservas, saldo,
        TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true), integridade, decisao)
    private val solicitante = Solicitante("7", "Financeiro")

    init {
        situacao(Status.aberto)
        entregas()
        whenever(pedidos.getByContrato(any<Contrato>(), any())).thenReturn(PageImpl(listOf()))
        whenever(invoices.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to "[]")))
        whenever(devolucao.executarSobTrava(eq(1), any(), any(), any())).thenAnswer {
            listOf(DocumentoGerado("DEVOLUCAO", 100 + it.getArgument<Int>(1), null))
        }
    }

    private fun situacao(status: Status) {
        val c = Contrato(10, "C1", mutableListOf(), 1, "Cliente", 1).also { it.DocEntry = 1; it.U_status = status }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(c))))
    }

    private fun linha(entry: Int, pago: String = "0", apropriado: String = "0", status: String = "O") =
        AdiantamentoContrato(entry, entry, "2027-01-01", BigDecimal("500"), "N", status, BigDecimal(pago), BigDecimal(apropriado), 0)

    private fun adiantamentos(vararg linhas: AdiantamentoContrato) = whenever(classificacao.classificar(1)).thenReturn(linhas.toList())

    @Test
    fun `devolve os adiantamentos em aberto e so depois cancela o contrato`() {
        adiantamentos(linha(3), linha(4))
        assertEquals(listOf(103, 104), service.executar(1, solicitante).map { it.docEntry })
        inOrder(devolucao, contratos) {
            verify(devolucao).conferir(1, 3)
            verify(devolucao).conferir(1, 4)
            verify(devolucao).executarSobTrava(eq(1), eq(3), any(), any())
            verify(devolucao).executarSobTrava(eq(1), eq(4), any(), any())
            verify(contratos).update(any<String>(), eq("1"))
        }
    }

    @Test
    fun `boleto ativo no segundo adiantamento recusa antes de devolver o primeiro`() {
        adiantamentos(linha(3), linha(4))
        whenever(devolucao.conferir(1, 4)).thenThrow(IllegalStateException("Boleto ativo no banco"))
        assertEquals("NADA_GRAVADO", assertThrows<OperacaoNaoGravadaException> { service.executar(1, solicitante) }.codigo)
        verify(devolucao, never()).executarSobTrava(any(), any(), any(), any())
        verify(contratos, never()).update(any<String>(), any())
    }

    @Test
    fun `recusa do SAP depois da primeira devolucao e parcial, e repetir termina`() {
        adiantamentos(linha(3), linha(4))
        whenever(devolucao.executarSobTrava(eq(1), eq(4), any(), any())).thenAnswer { throw BatchRecusadoException("periodo fechado") }
        assertEquals("GRAVADO_PARCIAL", assertThrows<OperacaoParcialException> { service.executar(1, solicitante) }.codigo)
        verify(contratos, never()).update(any<String>(), any())

        adiantamentos()
        service.executar(1, solicitante)
        verify(contratos).update(any<String>(), eq("1"))
    }

    @Test
    fun `pago sem uso, retirada pendente e contrato bloqueado impedem`() {
        adiantamentos(linha(3, pago = "500", status = "C"))
        assertTrue("nenhuma entrega usou" in assertThrows<IllegalStateException> { service.executar(1, solicitante) }.message!!)
        adiantamentos()
        whenever(reservas.existem(1)).thenReturn(true)
        assertThrows<IllegalStateException> { service.executar(1, solicitante) }
        whenever(reservas.existem(1)).thenReturn(false)
        whenever(saldo.bloqueio(any())).thenReturn("concluído")
        assertThrows<IllegalStateException> { service.executar(1, solicitante) }
        verify(contratos, never()).update(any<String>(), any())
    }

    @Test
    fun `contrato entregue por completo nao e cancelado, na previa e ao encerrar`() {
        adiantamentos(linha(3))
        whenever(saldo.tudoEntregue(1)).thenReturn(true)
        val aviso = "O contrato já foi entregue por completo; ele será concluído, não cancelado."
        assertEquals(listOf(aviso), service.previa(1).bloqueios)
        assertTrue(aviso in assertThrows<OperacaoNaoGravadaException> { service.executar(1, solicitante) }.message!!)
        // o ja encerrado tem o motivo dele, sem os dois juntos
        whenever(saldo.bloqueio(any())).thenReturn("concluído")
        assertEquals(listOf("concluído"), service.previa(1).bloqueios)
        verify(devolucao, never()).executarSobTrava(any(), any(), any(), any())
        verify(contratos, never()).update(any<String>(), any())
    }

    private fun entrega(numero: Int, total: String, devolvido: String = "0", apropriado: String = "0", debito: String = "0", credito: String = "0",
                        reclassificacoes: Int = 1) = mapOf<String, Any?>("Nota" to numero, "DocNum" to "$numero", "Total" to total,
        "Devolvido" to devolvido, "Devolucoes" to 0, "Apropriado" to apropriado, "Apropriacoes" to 0, "Reclassificacoes" to reclassificacoes,
        "Estornos" to 0, "Debito" to debito, "Credito" to credito)

    private fun entregas(vararg linhas: Map<String, Any?>) {
        whenever(odbc.consultar(any(), eq(mapOf("contrato" to 1, "conta" to "2.1.2.001.00004")), any())).thenReturn(QueryResponse(rows = linhas.toList()))
    }

    /** Contrato 29 de homologacao: notas fechadas pelo VFET, adiantamento em aberto com o boleto cancelado, e nada impedia. */
    @Test
    fun `entrega fechada pelo VFET e nao apropriada impede, na previa e ao encerrar`() {
        adiantamentos(linha(3))
        entregas(entrega(117319, "1198", debito = "1198"), entrega(122128, "599.50", debito = "599.50"), entrega(5, "100", apropriado = "100"))
        val aviso = "Há entregas sem apropriação (${BigDecimal("1797.50").emReais()}, NF 117319, 122128); quite ou aproprie antes de encerrar."
        assertEquals(listOf(aviso), service.previa(1).bloqueios)
        val erro = assertThrows<OperacaoNaoGravadaException> { service.executar(1, solicitante) }
        assertTrue(aviso in erro.message!!, erro.message)
        verify(devolucao, never()).executarSobTrava(any(), any(), any(), any())
        verify(contratos, never()).update(any<String>(), any())
    }

    @Test
    fun `entrega devolvida em parte impede so pelo que ficou com o cliente`() {
        adiantamentos()
        entregas(entrega(7, "1000", devolvido = "400", debito = "600"))
        assertTrue(BigDecimal("600").emReais() in service.previa(1).bloqueios.single())
        // o estorno (VFDV) da devolucao entrou e ainda nao foi conciliado com o VFET
        entregas(entrega(7, "1000", devolvido = "400", debito = "1000", credito = "400"))
        assertTrue(BigDecimal("600").emReais() in service.previa(1).bloqueios.single())
    }

    @Test
    fun `entrega quitada nao impede`() {
        adiantamentos(linha(3))
        entregas(
            entrega(1, "1000", apropriado = "1000"),
            entrega(2, "1000", apropriado = "999.99"),                                  // spread absorvido
            entrega(3, "1000"),                                                         // acertada a mao no SAP (contrato 163)
            entrega(4, "0", reclassificacoes = 0),                                      // sacou o adiantamento direto
            entrega(5, "1000", reclassificacoes = 0))                                   // devolvida sem documento base (contrato 100)
        assertEquals(emptyList<String>(), service.previa(1).bloqueios)
        service.executar(1, solicitante)
        verify(contratos).update(any<String>(), eq("1"))
    }

    /** A devolucao ou a apropriacao ja existe, mas a rotina ainda nao terminou a conta: encerrar espera. */
    @Test
    fun `redutora com debito aberto impede mesmo com a devolucao ou a apropriacao feita`() {
        adiantamentos()
        entregas(entrega(5, "1000", apropriado = "1000", debito = "1000", credito = "1000"))
        assertTrue(BigDecimal("1000").emReais() in service.previa(1).bloqueios.single())
        entregas(entrega(4, "1000", devolvido = "1000", debito = "1000"))
        assertEquals(listOf("A devolução da NF 4 ainda não foi conciliada; procure o financeiro."), service.previa(1).bloqueios)
        assertThrows<OperacaoNaoGravadaException> { service.executar(1, solicitante) }
        verify(contratos, never()).update(any<String>(), any())
    }

    /** Contrato 669: a entrega voltou inteira, e a tela mandava quitar ou apropriar. */
    @Test
    fun `entrega devolvida inteira nao entra no valor a quitar das outras`() {
        adiantamentos()
        entregas(entrega(4, "1000", devolvido = "1000", debito = "1000"), entrega(5, "300", debito = "300"))
        assertEquals(listOf("Há entregas sem apropriação (${BigDecimal("300").emReais()}, NF 5); quite ou aproprie antes de encerrar.",
            "A devolução da NF 4 ainda não foi conciliada; procure o financeiro."), service.previa(1).bloqueios)
    }

    /** Contratos 29 e 132: a lista impedia retirada e troca, mas nao o encerramento. */
    @Test
    fun `contrato a espera de decisao nao encerra, com ou sem adiantamento em aberto`() {
        whenever(decisao.motivo(1)).thenReturn(BloqueioDecisaoContrato.MENSAGEM)
        listOf(arrayOf(linha(3)), arrayOf()).forEach { lista ->
            adiantamentos(*lista)
            assertEquals(listOf(BloqueioDecisaoContrato.MENSAGEM + "."), service.previa(1).bloqueios)
            listOf(true, false).forEach { devolver ->
                val erro = assertThrows<OperacaoNaoGravadaException> { service.executar(1, solicitante, devolver) }
                assertEquals(BloqueioDecisaoContrato.MENSAGEM + ".", erro.message)
                assertTrue(erro.cause is SituacaoRecusadaException)
            }
        }
        verify(devolucao, never()).executarSobTrava(any(), any(), any(), any())
        verify(contratos, never()).update(any<String>(), any())
    }

    @Test
    fun `sem adiantamento em aberto a entrega a cobrar tambem impede`() {
        adiantamentos()
        entregas(entrega(8, "50", debito = "50"))
        listOf(true, false).forEach { assertThrows<OperacaoNaoGravadaException> { service.executar(1, solicitante, it) } }
        verify(contratos, never()).update(any<String>(), any())
    }

    /** O VFET que fecha a nota entre as duas leituras tem de aparecer na segunda. */
    @Test
    fun `nota aberta e lida antes da divida das entregas`() {
        adiantamentos()
        service.previa(1)
        inOrder(invoices, odbc) {
            verify(invoices).get(any<Filter>())
            verify(odbc).consultar(any(), any(), any())
        }
    }

    @Test
    fun `sem conseguir ler as entregas o contrato nao e encerrado`() {
        adiantamentos(linha(3))
        whenever(odbc.consultar(any(), any(), any())).thenThrow(IllegalStateException("odbc fora"))
        assertThrows<IllegalStateException> { service.executar(1, solicitante) }
        verify(devolucao, never()).executarSobTrava(any(), any(), any(), any())
        verify(contratos, never()).update(any<String>(), any())
    }

    @Test
    fun `adiantamento pago e todo usado nao impede cancelar o resto`() {
        adiantamentos(linha(2, pago = "500", apropriado = "500", status = "C"), linha(3))
        service.executar(1, solicitante)
        verify(devolucao, never()).executarSobTrava(eq(1), eq(2), any(), any())
        verify(contratos).update(any<String>(), eq("1"))
    }

    @Test
    fun `rota antiga recusa adiantamento em aberto e contrato ja cancelado nao grava de novo`() {
        adiantamentos(linha(3))
        assertThrows<IllegalStateException> { service.executar(1, solicitante, devolverAbertos = false) }
        situacao(Status.cancelado)
        assertEquals(0, service.executar(1, solicitante).size)
        verify(contratos, never()).update(any<String>(), any())
    }

    /** Contrato 727: R$ 0,01 em aberto que o portal nao tem como quitar. O limite e do contrato, nao de cada nota. */
    @Test
    fun `ate dez centavos no contrato nao impedem, onze impedem`() {
        adiantamentos(linha(3))
        entregas(entrega(1, "100", debito = "0.05"), entrega(2, "100", debito = "0.06"))
        assertTrue(BigDecimal("0.11").emReais() in service.previa(1).bloqueios.single())
        assertThrows<OperacaoNaoGravadaException> { service.executar(1, solicitante) }
        entregas(entrega(1, "100", debito = "0.05"), entrega(2, "100", debito = "0.05"))
        assertEquals(emptyList<String>(), service.previa(1).bloqueios)
        service.executar(1, solicitante)
        verify(contratos).update(any<String>(), eq("1"))
    }

    @Test
    fun `um centavo do cliente parado no adiantamento usado impede cancelar`() {
        adiantamentos(linha(5, pago = "500", apropriado = "499.99", status = "C"))
        assertTrue("nenhuma entrega usou" in service.previa(1).bloqueios.single())
        adiantamentos(linha(5, pago = "500", apropriado = "500", status = "C"))
        assertEquals(emptyList<String>(), service.previa(1).bloqueios)
    }

    @Test
    fun `previa mostra todos os impedimentos de uma vez e consulta o banco uma vez para todos os abertos`() {
        adiantamentos(linha(3), linha(4), linha(5, pago = "500", apropriado = "500", status = "C"))
        whenever(devolucao.bloqueiosDoBanco(listOf(linha(3), linha(4)), 1)).thenReturn(listOf("boleto ativo"))
        whenever(classificacao.avisosDoPix(1, listOf(3, 4))).thenReturn(listOf("PIX válido"))
        val previa = service.previa(1)
        assertEquals(listOf("boleto ativo") to listOf("PIX válido"), previa.bloqueios to previa.avisos)
        assertEquals(listOf(3, 4), previa.devolver.map { it.docEntry })
        verify(devolucao).bloqueiosDoBanco(any(), any())

        entregas(entrega(1, "100", debito = "100"))
        val todos = service.previa(1).bloqueios
        assertEquals(2, todos.size, todos.toString())
        assertTrue("sem apropriação" in todos[0], todos[0])
        assertEquals(listOf("boleto ativo"), todos.drop(1))
    }

    @Test
    fun `sem adiantamento em aberto a previa nao consulta o banco`() {
        adiantamentos(linha(5, pago = "500", apropriado = "500", status = "C"))
        service.previa(1)
        verify(devolucao, never()).bloqueiosDoBanco(any(), any())
    }
}
