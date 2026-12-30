package br.andrew.sap.services.comercial.operacao

import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.security.concurrent.DelegatingSecurityContextRunnable
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Executor

@Configuration
class ExecutorOperacoesVendaFuturaConfiguration {
    @Bean("vendaFuturaOperacoesExecutor")
    fun vendaFuturaOperacoesExecutor(): Executor = ThreadPoolTaskExecutor().apply {
        corePoolSize = 2
        maxPoolSize = 2
        queueCapacity = 50
        setThreadNamePrefix("vf-operacao-")
        setWaitForTasksToCompleteOnShutdown(true)
        setAwaitTerminationSeconds(60)
        initialize()
    }
}

data class Submissao(val operacao: OperacaoVendaFutura, val nova: Boolean)

/**
 * Runs contract operations that do not fit the ~1.6 s proxy limit: the request returns 202 with the
 * operation id and the screen polls its state.
 *
 * The action itself must take the contract lock, revalidate everything in SAP and be idempotent
 * (detect a completed write and return its documents), because an unknown result (timeout) leaves
 * the operation in ERRO and the user retries it.
 */
@Component
class ExecutorOperacoesVendaFutura(
    private val store: OperacaoStore,
    private val trava: TravaContratoVendaFutura,
    @Qualifier("vendaFuturaOperacoesExecutor") private val executor: Executor,
) {
    private val logger = LoggerFactory.getLogger(ExecutorOperacoesVendaFutura::class.java)

    /** A operacao que morreu com a aplicacao fica PENDENTE ou EXECUTANDO: a tela esperaria para sempre em vez de oferecer a repeticao. */
    fun consultar(id: String): OperacaoVendaFutura? = store.buscar(id)?.let {
        if (!it.situacao.ativa || !abandonada(it)) it
        else it.com(SituacaoOperacao.ERRO, "A operação foi interrompida antes de terminar. Tente novamente: a nova tentativa confere no SAP " +
            "o que já foi gravado antes de escrever.").copy(codigo = RESULTADO_DESCONHECIDO)
    }

    fun iniciar(id: String, tipo: String, contrato: Int, usuario: String, acao: () -> List<DocumentoGerado>): Submissao =
        iniciarComResultado(id, tipo, contrato, usuario) { ResultadoOperacao(acao()) }

    /**
     * Como [iniciar], mas a operacao CONCLUIDA so e devolvida se [concluidaValida] confirmar que o resultado ainda
     * vale no SAP (ex.: o adiantamento continua vinculado). Senao roda de novo com o mesmo id.
     */
    fun iniciar(id: String, tipo: String, contrato: Int, usuario: String, concluidaValida: (OperacaoVendaFutura) -> Boolean,
                acao: () -> List<DocumentoGerado>): Submissao =
        iniciarComResultado(id, tipo, contrato, usuario, concluidaValida) { ResultadoOperacao(acao()) }

    /** Same as [iniciar], for actions that also report warnings ([ResultadoOperacao.avisos]). */
    fun iniciarComResultado(id: String, tipo: String, contrato: Int, usuario: String, acao: () -> ResultadoOperacao): Submissao =
        iniciarComResultado(id, tipo, contrato, usuario, { true }, acao)

    fun iniciarComResultado(id: String, tipo: String, contrato: Int, usuario: String,
                            concluidaValida: (OperacaoVendaFutura) -> Boolean,
                            acao: () -> ResultadoOperacao): Submissao {
        val existente = store.buscar(id)
        if (existente != null && ((existente.situacao == SituacaoOperacao.CONCLUIDO && concluidaValida(existente)) ||
                (existente.situacao.ativa && !abandonada(existente))))
            return Submissao(existente, false)
        if (existente == null && trava.ocupado(contrato))
            throw ContratoOcupadoException("Já existe uma operação em andamento para este contrato")
        val operacao = OperacaoVendaFutura(id, tipo, contrato, SituacaoOperacao.PENDENTE, usuario, "Aguardando execução",
            execucao = UUID.randomUUID().toString())
        // Two retries of the same failed operation (double click, two tabs): only one wins the
        // ERRO -> PENDENTE swap and is queued; the other just gets the current state.
        val registrada = if (existente == null) store.criar(operacao) else store.substituir(existente, operacao)
        if (!registrada) return Submissao(store.buscar(id) ?: operacao, false)
        try {
            // leva o usuario logado para a thread do job: o rastreio (U_portal_* e historico do contrato) le dele
            executor.execute(DelegatingSecurityContextRunnable { executar(operacao, acao) })
        } catch (e: Exception) {
            val erro = operacao.com(SituacaoOperacao.ERRO, "Fila de operações cheia; tente novamente em instantes")
                .copy(codigo = FILA_CHEIA)
            store.substituir(operacao, erro)
            return Submissao(erro, true)
        }
        return Submissao(store.buscar(id) ?: operacao, true)
    }

    /** An instance that died mid-run leaves the state active; without the contract lock it can restart. */
    private fun abandonada(operacao: OperacaoVendaFutura): Boolean =
        OffsetDateTime.parse(operacao.atualizadaEm).plus(ABANDONO).isBefore(OffsetDateTime.now()) &&
            !trava.ocupado(operacao.contrato)

    private fun executar(operacao: OperacaoVendaFutura, acao: () -> ResultadoOperacao) {
        val executando = operacao.com(SituacaoOperacao.EXECUTANDO, "Em execução")
        if (!store.substituir(operacao, executando)) {
            logger.info("Operacao {} foi assumida por outra execucao; esta nao roda", operacao.id)
            return
        }
        val final = try {
            val resultado = acao()
            executando.com(SituacaoOperacao.CONCLUIDO, if (resultado.avisos.isEmpty()) "Concluído" else "Concluído com avisos",
                resultado.documentos, resultado.avisos)
        } catch (e: BatchRecusadoException) {
            executando.com(SituacaoOperacao.ERRO, "O SAP recusou a operação e nada foi gravado: ${e.message}")
        } catch (e: ContratoOcupadoException) {
            executando.com(SituacaoOperacao.ERRO, e.message)
        } catch (e: IllegalArgumentException) {
            comErro(executando, e)
        } catch (e: IllegalStateException) {
            comErro(executando, e)
        } catch (e: Exception) {
            logger.error("Operacao {} do contrato {} terminou sem resultado conhecido", operacao.id, operacao.contrato, e)
            executando.com(SituacaoOperacao.ERRO, "Resultado desconhecido (${e.message}). " +
                "Tente novamente: a nova tentativa confere no SAP o que já foi gravado antes de escrever.")
                .copy(codigo = RESULTADO_DESCONHECIDO)
        }
        try {
            if (!store.substituir(executando, final))
                logger.warn("Operacao {} mudou durante a execucao; o resultado {} nao sobrescreve o estado novo", operacao.id, final)
        } catch (e: Exception) {
            logger.error("Nao foi possivel registrar o resultado da operacao {}: {}", operacao.id, final, e)
        }
    }

    private fun comErro(executando: OperacaoVendaFutura, e: Exception): OperacaoVendaFutura {
        val erro = e as? ErroComCodigo
        return executando.com(SituacaoOperacao.ERRO, e.message, erro?.documentos.orEmpty()).copy(codigo = erro?.codigo)
    }

    companion object {
        private val ABANDONO = Duration.ofMinutes(5)
        /** Codigo do erro quando a operacao nem entrou na fila: nada rodou, pode repetir. */
        const val FILA_CHEIA = "FILA_CHEIA"
        /** Codigo da falha inesperada: nao se sabe se gravou. A tela decide por ele, nao pelo texto. */
        const val RESULTADO_DESCONHECIDO = "RESULTADO_DESCONHECIDO"
    }
}
