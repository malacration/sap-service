package br.andrew.sap.schedules.desonerado

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Order
import br.andrew.sap.infrastructure.odata.OrderBy
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.documents.CalculoRecusadoException
import br.andrew.sap.services.documents.DescontoNoCabecalhoException
import org.slf4j.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Uma passada do job de ICMS desonerado pelos documentos pendentes. Cada job guarda a sua instancia, com as recusas e os avisos ja dados;
 * o documento que sai da lista de pendentes sai daqui tambem.
 *
 * O que o SAP recusou volta a ser tentado depois de 1, 2, 4... ate 15 minutos, ou na proxima passada se alguem gravou o documento. Falha de
 * conexao ou de tempo nao espera, e quem vai faturar calcula na hora, sem passar por aqui. O teto e baixo porque o motivo pode ser resolvido
 * fora do documento (titulo vencido, cidade do cliente), e a aprovacao de rascunho e a nota feita direto no SAP dependem deste job.
 */
class LoteDesonerado(private val logger: Logger) {
    private class Recusa(val versao: String?, val motivo: String, val seguidas: Int, val proxima: Instant)

    internal var clock: Clock = Clock.systemUTC()
    private val avisados = mutableMapOf<Int, Instant>()
    private val recusas = mutableMapOf<Int, Recusa>()
    private val mudancas = mutableMapOf<Int, Int>()

    /** [calcular] devolve false quando o documento mudou no meio e nada foi gravado. */
    fun rodar(servico: EntitiesService<*>, filtro: Filter, calcular: (Document) -> Boolean) {
        // Todas as paginas antes de calcular: o documento calculado sai do filtro e deslocaria a pagina seguinte, e os que falham
        // sempre nao podem ocupar a primeira pagina e esconder os outros.
        val pendentes = servico.getAllNextBy(servico.get(filtro, OrderBy("DocEntry", Order.ASC)), Document::class.java)
        val comDesconto = mutableSetOf<Int>()
        val mudaram = mutableSetOf<Int>()
        pendentes.forEach {
            val recusa = recusas[it.docEntry]
            if (recusa != null && recusa.versao == it.versaoSap && clock.instant().isBefore(recusa.proxima)) return@forEach
            try {
                if (!calcular(it)) it.docEntry?.let { id -> mudaram += id; avisarMudanca(id, it.docNum) }
            } catch (e: DescontoNoCabecalhoException) {
                if (e.recusadoPeloSap) recusado(it, e.paraLog)
                else {
                    it.docEntry?.let(comDesconto::add)
                    avisarDesconto(it.docEntry, e)
                }
            } catch (e: CalculoRecusadoException) {
                recusado(it, e.message!!)
            } catch (e: Throwable) {
                logger.error("erro ao tentar calcular desonerado. DocNum ${it.docNum}", e)
            }
        }
        avisados.keys.retainAll(comDesconto)
        mudancas.keys.retainAll(mudaram)
        recusas.keys.retainAll(pendentes.mapNotNull { it.docEntry }.toSet())
    }

    /** Uma linha por motivo novo, sem o corpo do documento. */
    private fun recusado(documento: Document, texto: String) {
        val docEntry = documento.docEntry ?: return
        val motivo = texto.take(500)
        val antes = recusas[docEntry]
        val seguidas = if (antes != null && antes.versao == documento.versaoSap) antes.seguidas + 1 else 1
        recusas[docEntry] = Recusa(documento.versaoSap, motivo, seguidas,
            clock.instant().plus(Duration.ofMinutes((1L shl (seguidas - 1).coerceAtMost(4)).coerceAtMost(15))))
        if (antes?.motivo != motivo) logger.warn("ICMS desonerado pendente. $motivo")
    }

    /** Uma mudanca no meio e normal; varias passadas seguidas, nao. Avisa depois de um minuto e de hora em hora (passada de 15 s). */
    private fun avisarMudanca(docEntry: Int, docNum: String?) {
        val seguidas = mudancas.merge(docEntry, 1, Int::plus)!!
        if (seguidas % 240 == 4) logger.warn("ICMS desonerado pendente. DocNum $docNum mudou no SAP durante o calculo em $seguidas passadas seguidas")
    }

    /** O documento volta a cada 15 s ate mudarem o desconto: avisa na primeira vez e depois de hora em hora. */
    private fun avisarDesconto(docEntry: Int?, e: DescontoNoCabecalhoException) {
        val agora = clock.instant()
        if (docEntry == null || avisados[docEntry]?.let { Duration.between(it, agora) < Duration.ofHours(1) } == true) return
        avisados[docEntry] = agora
        logger.warn("ICMS desonerado pendente. ${e.paraLog}")
    }
}
