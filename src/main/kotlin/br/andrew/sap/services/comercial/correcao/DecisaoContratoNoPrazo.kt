package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.operacao.ErroComCodigo
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeoutException

/** A leitura continua no servidor; consultar de novo aproveita o resultado dela. */
class ConsultaEmAndamentoException : IllegalStateException("A consulta está demorando mais que o normal. Consulte de novo em alguns segundos."),
    ErroComCodigo {
    override val codigo = "EM_ANDAMENTO"
}

/**
 * [DecisaoContratoService] para a tela: o proxy corta a resposta em cerca de 1,6 s, e esta e a unica tela que libera os contratos
 * bloqueados. Com o SAP normal a consulta sai bem antes do [prazo]; com ele lento, a tela recebe uma mensagem em vez de um corte e
 * a leitura continua no servidor.
 */
@Service
class DecisaoContratoNoPrazo(private val decisoes: DecisaoContratoService) {
    private class Fim(val resultado: Result<List<ContratoExcluidoPrevia>>, val em: Instant)
    private class Consulta(val mudancas: Int, val desde: Instant, val leitura: Leitura<Fim>)

    private val logger = LoggerFactory.getLogger(DecisaoContratoNoPrazo::class.java)

    internal var prazo: Duration = Duration.ofMillis(1200)
    internal var agora: () -> Instant = Instant::now

    /** So a consulta que passou do prazo: quem consulta de novo espera por ela em vez de comecar outra. */
    private var atrasada: Consulta? = null
    /** Conta as decisoes gravadas e as correcoes aplicadas: uma leitura comecada antes nao serve para quem consulta depois. */
    private var mudancas = 0

    fun listar(): List<ContratoExcluidoPrevia> {
        val guardada = aproveitavel()
        val consulta = guardada ?: Consulta(synchronized(this) { mudancas }, agora(),
            Leitura { Fim(runCatching { avisarFalhaTardia("a consulta dos contratos excluidos") { decisoes.listar() } }, agora()) })
        val fim = try { consulta.leitura.ler(prazo) } catch (e: TimeoutException) {
            // so a que comecou aqui: a guardada pode ter sido abandonada enquanto esta consulta esperava
            if (guardada == null) synchronized(this) { if (consulta.mudancas == mudancas) atrasada = consulta }
            throw ConsultaEmAndamentoException()
        }
        esquecer(consulta)
        return fim.resultado.getOrThrow()
    }

    /** Uma correcao foi aplicada (ou parou no meio): o que foi lido antes dela nao vale mais. */
    @Synchronized
    fun descartarAtrasada() { mudancas++; atrasada = null }

    /** Depois do prazo ninguem espera a resposta: sem o log, a falha sumia. */
    private fun <T> avisarFalhaTardia(oQue: String, bloco: () -> T): T {
        val inicio = System.nanoTime()
        try { return bloco() } catch (e: Exception) {
            if (System.nanoTime() - inicio >= prazo.toNanos()) logger.error("Correcao de pendencias: {} passou do prazo da tela e falhou", oQue, e)
            throw e
        }
    }

    /** Sem prazo: gravar no SAP passa do corte do proxy (cerca de 3 s em homologacao), entao roda como operacao, fora da requisicao. */
    fun registrar(contrato: Int, motivo: String?, usuario: User, resolvidas: List<String>): ContratoExcluidoPrevia =
        // antes de a operacao aparecer terminada: e ai que a tela consulta os contratos de novo
        try { decisoes.registrar(contrato, motivo, usuario, resolvidas) } finally { descartarAtrasada() }

    fun validar(contrato: Int, motivo: String?, resolvidas: List<String>): String = decisoes.validar(contrato, motivo, resolvidas)

    @Synchronized
    private fun aproveitavel(): Consulta? {
        val consulta = atrasada ?: return null
        if (!consulta.leitura.terminou) {
            if (consulta.desde.plus(ABANDONO_LEITURA).isAfter(agora())) return consulta
            logger.warn("Consulta dos contratos excluidos nao terminou desde {}: abandonada, a proxima le de novo", consulta.desde)
            atrasada = null
            return null
        }
        // a falha vale mais tempo: descartada, quem consulta so veria "esta demorando" enquanto o SAP lento falhasse
        val fim = consulta.leitura.ler()
        if (fim.em.plus(if (fim.resultado.isSuccess) VALIDADE else VALIDADE_FALHA).isAfter(agora())) return consulta
        atrasada = null
        return null
    }

    @Synchronized
    private fun esquecer(consulta: Consulta) { if (atrasada === consulta) atrasada = null }

    private companion object {
        val VALIDADE: Duration = Duration.ofSeconds(15)
        val VALIDADE_FALHA: Duration = Duration.ofMinutes(5)
    }
}
