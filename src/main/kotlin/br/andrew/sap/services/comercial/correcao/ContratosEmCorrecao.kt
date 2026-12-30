package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.services.comercial.ListaCorrecaoPendencias
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * O que as rotinas automaticas ainda pulam: o [CatalogoCorrecoes] menos os contratos com TODAS as correcoes terminadas. O que
 * espera a decisao de uma pessoa so sai depois que um admin a registra ([DecisaoContratoService]), e as correcoes dele tambem
 * precisam ter terminado. Correcao em lote feita a mao no SAP nao tem marca: o log avisa e o contrato continua fora ate um admin aceita-la.
 *
 * Sem conseguir conferir, nada e liberado.
 */
@Component
class ContratosEmCorrecao(private val catalogo: CatalogoCorrecoes, private val correcao: CorrecaoPendenciaService,
                          private val decisoes: DecisaoContratoService) : ListaCorrecaoPendencias {
    private val logger = LoggerFactory.getLogger(ContratosEmCorrecao::class.java)

    /** So cresce: a marca nunca sai do historico, e o movimento normal do contrato liberado nao pode prende-lo de novo. */
    private val liberados = ConcurrentHashMap.newKeySet<Int>()
    private val avisadas = mutableSetOf<String>()
    private var conferidoEm: Instant? = null
    internal var agora: () -> Instant = Instant::now
    private val conferindo = AtomicBoolean()
    /** Sem o usuario da requisicao: o que a conferencia gravar no historico sai em nome do sistema, como nas rotinas. */
    internal var emSegundoPlano: (Runnable) -> Unit = { Thread.ofVirtual().name("vf-correcao-lista").start(it) }

    override fun contemContrato(contrato: Int): Boolean = catalogo.contemContrato(contrato) && !liberado(contrato)
    override fun contemNota(docEntry: Int): Boolean = catalogo.contratosDaNota(docEntry).any { !liberado(it) }
    override fun contemDevolucao(docEntry: Int): Boolean = catalogo.contratosDaDevolucao(docEntry).any { !liberado(it) }

    override fun contemContratoSemEsperar(contrato: Int): Boolean = catalogo.contemContrato(contrato) && !liberadoNaUltima(contrato)
    override fun contemDevolucaoSemEsperar(docEntry: Int): Boolean = catalogo.contratosDaDevolucao(docEntry).any { !liberadoNaUltima(it) }

    /** So as rotinas nao bastam para renovar: sem nota da lista pendente elas nao perguntam, e o contrato ja corrigido seria recusado para sempre. */
    private fun liberadoNaUltima(contrato: Int): Boolean {
        if (contrato in liberados) return true
        if (conferindo.compareAndSet(false, true)) try {
            emSegundoPlano { try { liberado(contrato) } finally { conferindo.set(false) } }
        } catch (e: Exception) { conferindo.set(false); throw e }
        return false
    }

    /** As rotinas perguntam nota a nota: o SAP e lido uma vez por rodada, para a lista inteira. */
    @Synchronized
    private fun liberado(contrato: Int): Boolean {
        if (contrato in liberados) return true
        val momento = agora()
        if (conferidoEm?.plus(INTERVALO)?.isAfter(momento) != true) {
            conferidoEm = momento
            try {
                conferir()
            } catch (e: Exception) {
                logger.warn("Correcao de pendencias: nao foi possivel conferir as correcoes concluidas; nenhum contrato a mais e liberado", e)
            }
        }
        return contrato in liberados
    }

    private fun conferir() {
        // o que se resolve por uma correcao da lista sai com ela, como os contratos so com correcoes
        val excluidos = catalogo.excluidos.filter { it.resolvidoPor == null }.map { it.contrato }.toSet() - liberados
        val decididos = if (excluidos.isEmpty()) emptySet() else decisoes.decididos(excluidos).intersect(excluidos)
        val porContrato = catalogo.itens.filter { it.contrato !in liberados && (it.contrato !in excluidos || it.contrato in decididos) }
            .groupBy { it.contrato }
        val andamento = if (porContrato.isEmpty()) emptyMap() else correcao.andamento(porContrato.values.flatten())
        (porContrato.keys + decididos).forEach { contrato ->
            val itens = porContrato[contrato].orEmpty()
            if (itens.all { andamento[it.id] == AndamentoCorrecao.CONCLUIDA }) {
                liberados += contrato
                logger.info("Contrato [{}]: nenhuma correcao ou decisao pendente; volta para as rotinas automaticas", contrato)
            }
            itens.filter { andamento[it.id] == AndamentoCorrecao.SEM_MARCA && avisadas.add(it.id) }.forEach {
                logger.warn("Contrato [{}] continua fora das rotinas automaticas: a correcao {} foi resolvida a mao no SAP ou o SAP mudou, " +
                    "e ela nao foi aplicada pela tela. Confira e registre a decisao em Correcao de pendencias", contrato, it.id)
            }
        }
    }

    private companion object {
        val INTERVALO: Duration = Duration.ofMinutes(5)
    }
}
