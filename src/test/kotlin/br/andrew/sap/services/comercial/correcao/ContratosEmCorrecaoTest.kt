package br.andrew.sap.services.comercial.correcao

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import java.time.Instant

/** O contrato volta para as rotinas quando todas as correcoes dele terminam pela tela, e so nesse caso. */
class ContratosEmCorrecaoTest {
    private val catalogo = CatalogoCorrecoes("SBOGRUPOROVEMA")
    private val correcao = mock<CorrecaoPendenciaService>()
    private val decisoes = mock<DecisaoContratoService>()
    private val decididos = mutableSetOf<Int>()
    private val andamento = mutableMapOf<String, AndamentoCorrecao>()
    private var momento = Instant.parse("2026-12-22T12:00:00Z")
    private val lista = ContratosEmCorrecao(catalogo, correcao, decisoes).also { it.agora = { momento } }
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(ContratosEmCorrecao::class.java) as Logger

    /** Contrato 174: C3-61846, C2-65175 e C7-71949. */
    private val itens = catalogo.itens.filter { it.contrato == 174 }
    /** O 22 nao espera decisao: sai quando a propria correcao termina ([ContratoExcluido.resolvidoPor]). */
    private val excluidos = catalogo.excluidos.filter { it.resolvidoPor == null }.map { it.contrato }

    @BeforeEach
    fun preparar() {
        responder()
        log.start(); logger.addAppender(log)
    }

    @AfterEach
    fun limpar() { logger.detachAppender(log) }

    private fun responder() {
        whenever(decisoes.decididos(any())).doAnswer { decididos.toSet() }
        whenever(correcao.andamento(any())).doAnswer { c ->
        c.getArgument<List<CorrecaoPendencia>>(0).associate { it.id to (andamento[it.id] ?: AndamentoCorrecao.PENDENTE) } }
    }

    private fun proximaRodada() { momento = momento.plusSeconds(600) }
    private fun avisos() = log.list.filter { it.level == Level.WARN }.map { it.formattedMessage }

    @Test
    fun `sai da lista so com todas as correcoes terminadas`() {
        assertEquals(3, itens.size)
        val nota = itens.first().notas.single()
        val devolucao = itens.flatMap { it.esperado.documentos("ORIN") }.first().docEntry
        itens.dropLast(1).forEach { andamento[it.id] = AndamentoCorrecao.CONCLUIDA }
        assertTrue(lista.contemContrato(174) && lista.contemNota(nota) && lista.contemDevolucao(devolucao))

        andamento[itens.last().id] = AndamentoCorrecao.CONCLUIDA
        proximaRodada()
        assertFalse(lista.contemContrato(174) || lista.contemNota(nota) || lista.contemDevolucao(devolucao))
        assertTrue(lista.contemContrato(131), "os outros continuam")

        // o movimento normal muda a foto; o contrato nao volta
        andamento.clear()
        proximaRodada()
        assertFalse(lista.contemContrato(174))
        assertEquals(emptyList<String>(), avisos())
    }

    @Test
    fun `contrato a espera de decisao nao sai sozinho, mesmo com as correcoes terminadas`() {
        catalogo.itens.forEach { andamento[it.id] = AndamentoCorrecao.CONCLUIDA }
        excluidos.forEach { assertTrue(lista.contemContrato(it), "$it") }
        catalogo.excluidos.filter { it.resolvidoPor == null }.flatMap { it.documentos }.filter { it.tipo == "NOTA" }.forEach { assertTrue(lista.contemNota(it.docEntry), it.docNum) }
        val comLinhas = catalogo.itens.map { it.contrato }.toSet()
        assertEquals(5, comLinhas.count { it in excluidos })
        assertEquals(65, (comLinhas - excluidos.toSet()).count { !lista.contemContrato(it) })
        catalogo.itens.filter { it.contrato in excluidos }.flatMap { it.notas }.forEach { assertTrue(lista.contemNota(it), "$it") }
    }

    @Test
    fun `decisao registrada devolve o contrato, depois das correcoes dele`() {
        assertTrue(lista.contemContrato(717) && lista.contemContrato(177))
        decididos += setOf(717, 177, 999)
        assertTrue(lista.contemContrato(717), "so na proxima leitura")
        proximaRodada()
        assertFalse(lista.contemContrato(717), "sem correcao na lista, basta a decisao")
        assertTrue(lista.contemContrato(177), "ainda tem correcao")
        catalogo.itens.filter { it.contrato == 177 }.forEach { andamento[it.id] = AndamentoCorrecao.CONCLUIDA }
        proximaRodada()
        assertFalse(lista.contemContrato(177))
        (excluidos - setOf(717, 177)).forEach { assertTrue(lista.contemContrato(it), "$it") }

        // liberado uma vez, uma leitura que falha nao o prende
        whenever(decisoes.decididos(any())).doThrow(IllegalStateException("odbc fora"))
        proximaRodada()
        assertFalse(lista.contemContrato(717))
        assertTrue(lista.contemContrato(369))
    }

    @Test
    fun `empresa desconhecida para as rotinas em vez de liberar tudo`() {
        val desconhecida = ContratosEmCorrecao(CatalogoCorrecoes("OUTRA"), correcao, decisoes)
        listOf<() -> Boolean>({ desconhecida.contemContrato(1) }, { desconhecida.contemNota(1) }, { desconhecida.contemDevolucao(1) })
            .forEach { org.junit.jupiter.api.assertThrows<IllegalStateException> { it() } }
    }

    @Test
    fun `correcao resolvida a mao no SAP mantem o contrato fora e avisa uma vez`() {
        itens.forEach { andamento[it.id] = AndamentoCorrecao.CONCLUIDA }
        andamento["C2-65175"] = AndamentoCorrecao.SEM_MARCA
        repeat(3) { assertTrue(lista.contemContrato(174)); proximaRodada() }
        assertTrue("[174]" in avisos().single() && "C2-65175" in avisos().single())
    }

    @Test
    fun `sem conseguir ler o historico ninguem sai e a rodada seguinte tenta de novo`() {
        itens.forEach { andamento[it.id] = AndamentoCorrecao.CONCLUIDA }
        whenever(correcao.andamento(any())).doThrow(IllegalStateException("odbc fora"))
        repeat(5) { assertTrue(lista.contemContrato(174)) }
        verify(correcao, times(1)).andamento(any())
        assertEquals(1, avisos().size)
        org.mockito.Mockito.reset(correcao)
        responder()
        proximaRodada()
        assertFalse(lista.contemContrato(174))
    }

    @Test
    fun `a tela responde pela ultima conferencia e pede a proxima sem esperar`() {
        val pedidos = mutableListOf<Runnable>()
        lista.emSegundoPlano = { pedidos += it }
        val devolucao = itens.flatMap { it.esperado.documentos("ORIN") }.first().docEntry
        itens.forEach { andamento[it.id] = AndamentoCorrecao.CONCLUIDA }
        assertFalse(lista.contemContratoSemEsperar(1))
        assertTrue(pedidos.isEmpty())

        repeat(2) { assertTrue(lista.contemContratoSemEsperar(174) && lista.contemDevolucaoSemEsperar(devolucao)) }
        verifyNoInteractions(correcao, decisoes)
        pedidos.single().run()
        assertFalse(lista.contemContratoSemEsperar(174) || lista.contemDevolucaoSemEsperar(devolucao))

        // a que ainda esta na lista pede de novo, e a leitura segue uma por rodada
        assertTrue(lista.contemContratoSemEsperar(131))
        assertEquals(2, pedidos.size)
        pedidos.last().run()
        verify(correcao, times(1)).andamento(any())
    }

    @Test
    fun `le o SAP uma vez por rodada, e nem isso para o que nao esta na lista`() {
        assertFalse(lista.contemContrato(1) || lista.contemNota(1) || lista.contemDevolucao(1))
        verifyNoInteractions(correcao, decisoes)
        catalogo.itens.forEach { lista.contemContrato(it.contrato); it.notas.forEach(lista::contemNota) }
        verify(correcao, times(1)).andamento(any())
    }
}
