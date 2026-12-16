package br.andrew.sap.services.comercial.operacao

import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import java.time.OffsetDateTime
import java.util.concurrent.Executor

class ExecutorOperacoesVendaFuturaTest {
    private val redis = mock<ObjectProvider<StringRedisTemplate>>()
    private val store = RedisOperacaoStore(redis)
    private val pendentes = mutableListOf<Runnable>()
    private val trava = TravaContratoVendaFutura(redis)

    private fun executor(direto: Boolean = true) =
        ExecutorOperacoesVendaFutura(store, trava, Executor { if (direto) it.run() else pendentes += it })

    @Test
    fun `executa e guarda documentos, e reenvio do concluido nao executa de novo`() {
        var execucoes = 0
        val ex = executor()
        val primeira = ex.iniciar("op-1", "VINCULO", 1, "Fulano") { execucoes++; listOf(DocumentoGerado("DEVOLUCAO", 9, 90)) }
        assertTrue(primeira.nova)
        assertEquals(SituacaoOperacao.CONCLUIDO, primeira.operacao.situacao)
        assertEquals(listOf(DocumentoGerado("DEVOLUCAO", 9, 90)), primeira.operacao.documentos)
        val segunda = ex.iniciar("op-1", "VINCULO", 1, "Fulano") { execucoes++; emptyList() }
        assertFalse(segunda.nova)
        assertEquals(1, execucoes)
    }

    @Test
    fun `operacao pendente devolve o mesmo estado sem enfileirar outra`() {
        val ex = executor(direto = false)
        ex.iniciar("op-2", "VINCULO", 1, "Fulano") { emptyList() }
        val repetida = ex.iniciar("op-2", "VINCULO", 1, "Fulano") { emptyList() }
        assertFalse(repetida.nova)
        assertEquals(SituacaoOperacao.PENDENTE, repetida.operacao.situacao)
        assertEquals(1, pendentes.size)
    }

    @Test
    fun `recusa do SAP, conflito e falha desconhecida viram erro e podem ser repetidas`() {
        val ex = executor()
        val recusa = ex.iniciar("op-3", "VINCULO", 1, "Fulano") { throw BatchRecusadoException("3 - ORIN recusada") }
        assertEquals(SituacaoOperacao.ERRO, recusa.operacao.situacao)
        assertTrue(recusa.operacao.mensagem!!.contains("nada foi gravado"))
        val ocupado = ex.iniciar("op-3", "VINCULO", 1, "Fulano") { throw ContratoOcupadoException("ocupado") }
        assertEquals("ocupado", ocupado.operacao.mensagem)
        val desconhecida = ex.iniciar("op-3", "VINCULO", 1, "Fulano") { throw RuntimeException("timeout") }
        assertTrue(desconhecida.operacao.mensagem!!.contains("Resultado desconhecido"))
        val ok = ex.iniciar("op-3", "VINCULO", 1, "Fulano") { emptyList() }
        assertEquals(SituacaoOperacao.CONCLUIDO, ok.operacao.situacao)
    }

    @Test
    fun `contrato travado por outra operacao recusa nova operacao com 409`() {
        val ex = executor()
        trava.executar(5) {
            assertThrows<ContratoOcupadoException> { ex.iniciar("op-4", "VINCULO", 5, "Fulano") { emptyList() } }
        }
    }

    @Test
    fun `operacao ativa abandonada sem trava pode recomecar`() {
        val antiga = OffsetDateTime.now().minusMinutes(10).toString()
        store.salvar(OperacaoVendaFutura("op-5", "VINCULO", 1, SituacaoOperacao.EXECUTANDO, "Fulano", atualizadaEm = antiga))
        val nova = executor().iniciar("op-5", "VINCULO", 1, "Fulano") { emptyList() }
        assertTrue(nova.nova)
        assertEquals(SituacaoOperacao.CONCLUIDO, nova.operacao.situacao)
    }

    @Test
    fun `fila cheia registra erro`() {
        val ex = ExecutorOperacoesVendaFutura(store, trava, Executor { throw java.util.concurrent.RejectedExecutionException() })
        assertEquals(SituacaoOperacao.ERRO, ex.iniciar("op-6", "VINCULO", 1, "Fulano") { emptyList() }.operacao.situacao)
    }

    @Test
    fun `store usa redis quando existe e falha fechado`() {
        val template = mock<StringRedisTemplate>()
        val provider = mock<ObjectProvider<StringRedisTemplate>>()
        whenever(provider.ifAvailable).thenReturn(template)
        whenever(template.opsForValue()).thenThrow(RuntimeException("redis fora"))
        assertThrows<OperacaoIndisponivelException> { RedisOperacaoStore(provider).buscar("x") }
    }

    @Test
    fun `duas repeticoes da operacao com erro - so uma e enfileirada`() {
        val ex = executor(direto = false)
        val erro = OperacaoVendaFutura("op-7", "VINCULO", 1, SituacaoOperacao.ERRO, "Fulano", execucao = "antiga")
        store.salvar(erro)
        val pendente = erro.com(SituacaoOperacao.PENDENTE).copy(execucao = "a")
        assertTrue(store.substituir(erro, pendente))
        assertFalse(store.substituir(erro, erro.com(SituacaoOperacao.PENDENTE).copy(execucao = "b")))
        assertEquals("a", store.buscar("op-7")!!.execucao)

        store.salvar(erro)
        ex.iniciar("op-7", "VINCULO", 1, "Fulano") { emptyList() }
        val segunda = ex.iniciar("op-7", "VINCULO", 1, "Fulano") { emptyList() }
        assertFalse(segunda.nova)
        assertEquals(1, pendentes.size)
    }

    @Test
    fun `execucao que perdeu a vez nao roda nem sobrescreve o estado mais novo`() {
        var execucoes = 0
        val ex = executor(direto = false)
        ex.iniciar("op-8", "VINCULO", 1, "Fulano") { execucoes++; emptyList() }
        val maisNova = store.buscar("op-8")!!.copy(execucao = "outra", mensagem = "nova")
        store.salvar(maisNova)
        pendentes.single().run()
        assertEquals(0, execucoes)
        assertEquals(maisNova, store.buscar("op-8"))
    }

    @Test
    fun `resultado nao sobrescreve estado trocado durante a execucao`() {
        val r = executor().iniciar("op-9", "VINCULO", 1, "Fulano") {
            val atual = store.buscar("op-9")!!
            store.salvar(atual.copy(execucao = "outra"))
            throw ContratoOcupadoException("Operacao em andamento")
        }
        assertEquals(SituacaoOperacao.EXECUTANDO, store.buscar("op-9")!!.situacao)
        assertEquals("outra", store.buscar("op-9")!!.execucao)
        assertTrue(r.nova)
    }

    @Test
    fun `substituir no redis usa o script de compare-and-set`() {
        val template = mock<StringRedisTemplate>()
        val provider = mock<ObjectProvider<StringRedisTemplate>>()
        whenever(provider.ifAvailable).thenReturn(template)
        whenever(template.execute(any<RedisScript<Long>>(), any<List<String>>(), any<String>(), any<String>(), any<String>(), any<String>()))
            .thenReturn(0L)
        val op = OperacaoVendaFutura("x", "VINCULO", 1, SituacaoOperacao.ERRO, "F")
        assertFalse(RedisOperacaoStore(provider).substituir(op, op.com(SituacaoOperacao.PENDENTE)))
    }
}
