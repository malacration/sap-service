package br.andrew.sap.services.comercial.correcao

import org.springframework.security.concurrent.DelegatingSecurityContextRunnable
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Uma leitura guardada para a proxima consulta e abandonada se nao terminar neste tempo: o cliente do Service Layer nao tem limite
 * de espera, e uma chamada presa deixaria a tela em "esta demorando" ate reiniciar o servidor.
 */
internal val ABANDONO_LEITURA: Duration = Duration.ofMinutes(2)

/**
 * [bloco] comeca ja, em outra thread e com o usuario logado de quem chama. Serve para as consultas independentes rodarem juntas
 * (em sequencia, a lista inteira passava do corte de ~1,6 s do proxy) e para a tela esperar so ate um prazo.
 */
internal class Leitura<T>(bloco: () -> T) {
    private val inicio = System.nanoTime()
    private val tarefa = FutureTask(bloco)
    init { Thread.ofVirtual().name("vf-correcao-leitura").start(DelegatingSecurityContextRunnable(tarefa)) }

    val terminou: Boolean get() = tarefa.isDone

    /** Espera terminar; a falha sai como se [bloco] tivesse rodado aqui. */
    fun ler(): T = original { tarefa.get() }

    /** Lanca [TimeoutException] se nao terminou em [prazo]; o trabalho continua. */
    fun ler(prazo: Duration): T = original { tarefa.get(prazo.toMillis(), TimeUnit.MILLISECONDS) }

    /** Como [ler] com prazo, mas contado do comeco da leitura: o que quem chama fez enquanto isso ja gastou parte dele. */
    fun lerAte(prazo: Duration): T = ler((prazo - Duration.ofNanos(System.nanoTime() - inicio)).coerceAtLeast(Duration.ZERO))

    private fun original(get: () -> T): T = try { get() } catch (e: ExecutionException) { throw e.cause ?: e }
}
