package br.andrew.sap.services.comercial

import br.andrew.sap.services.comercial.correcao.ABANDONO_LEITURA
import br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException
import br.andrew.sap.services.comercial.correcao.Leitura
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException

/**
 * Consulta de tela com hora para responder: o proxy corta a resposta em cerca de 1,6 s e um pico do SAP passa disso. Vencido o
 * [prazo], contado do comeco da requisicao, a tela recebe [ConsultaEmAndamentoException] e a leitura continua no servidor; quem
 * consulta de novo com a mesma chave espera por ela em vez de comecar outra. No tempo normal cada consulta le de novo.
 */
abstract class ConsultaNoPrazo {
    private class Fim(val resultado: Result<Any?>, val em: Instant)
    private class Consulta(val desde: Instant, val inicio: Long, val leitura: Leitura<Fim>)

    private val logger = LoggerFactory.getLogger(javaClass)

    internal var prazo: Duration = Duration.ofMillis(1200)
    internal var agora: () -> Instant = Instant::now

    /** So as que passaram do prazo. */
    private val atrasadas = ConcurrentHashMap<Any, Consulta>()

    /**
     * [autorizar] roda em toda consulta: a leitura atrasada pode ter sido comecada por outro usuario. [mudou] recebe ha quanto tempo
     * a leitura atrasada comecou e diz se o dado foi gravado depois disso; ai ela nao serve mais. A resposta vem do Redis e cabe no mesmo
     * prazo: sem ela a tempo a leitura continua guardada, mas nao e entregue sem confirmar.
     */
    protected fun <T> ler(oQue: String, chave: Any, autorizar: (() -> Unit)? = null, mudou: ((Duration) -> Boolean)? = null, consultar: () -> T): T {
        val inicio = System.nanoTime()
        fun resta() = (prazo - Duration.ofNanos(System.nanoTime() - inicio)).coerceAtLeast(Duration.ZERO)
        fun <R> noPrazo(bloco: () -> R): R = try { Leitura(bloco).ler(resta()) } catch (e: TimeoutException) { throw ConsultaEmAndamentoException() }
        if (autorizar != null) noPrazo(autorizar)

        atrasadas.entries.removeIf { vencida(it.key, it.value) }
        fun velha(c: Consulta) = mudou != null &&
            noPrazo { mudou(Duration.ofNanos(System.nanoTime() - c.inicio)) }.also { if (it) atrasadas.remove(chave, c) }
        val atrasada = atrasadas[chave]?.takeUnless(::velha)
        val consulta = atrasada ?: Consulta(agora(), inicio, Leitura { executar(oQue, inicio, consultar) })
        val fim = try { consulta.leitura.ler(resta()) } catch (e: TimeoutException) {
            // so a que comecou aqui: a que ja estava guardada pode ter sido abandonada enquanto esta consulta esperava
            if (atrasada == null) atrasadas.putIfAbsent(chave, consulta)
            throw ConsultaEmAndamentoException()
        }
        // gravaram enquanto esperava por ela: a proxima consulta le de novo
        if (atrasada != null && velha(atrasada)) throw ConsultaEmAndamentoException()
        atrasadas.remove(chave, consulta)
        @Suppress("UNCHECKED_CAST")
        return fim.resultado.getOrThrow() as T
    }

    private fun executar(oQue: String, inicio: Long, consultar: () -> Any?): Fim {
        val resultado = runCatching { consultar() }
        // depois do prazo ninguem espera a resposta: sem o log, a falha sumia se a tela nao consultasse de novo
        resultado.exceptionOrNull()?.takeIf { System.nanoTime() - inicio >= prazo.toNanos() }
            ?.let { logger.error("{} passou do prazo da tela e falhou", oQue, it) }
        return Fim(resultado, agora())
    }

    private fun vencida(chave: Any, consulta: Consulta): Boolean {
        if (!consulta.leitura.terminou) {
            if (consulta.desde.plus(ABANDONO_LEITURA).isAfter(agora())) return false
            logger.warn("Consulta {} nao terminou desde {}: abandonada, a proxima le de novo", chave, consulta.desde)
            return true
        }
        val fim = consulta.leitura.ler()
        return !fim.em.plus(if (fim.resultado.isSuccess) VALIDADE else VALIDADE_FALHA).isAfter(agora())
    }

    private companion object {
        val VALIDADE: Duration = Duration.ofSeconds(15)
        val VALIDADE_FALHA: Duration = Duration.ofMinutes(1)
    }
}
