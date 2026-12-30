package br.andrew.sap.schedules.futura

import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit


@Component
@Profile("!test")
@ConditionalOnProperty(value = [
    "venda-futura.adiantamento-item",
    "venda-futura.conta-controle"], matchIfMissing = false)
class ConcluiContratosSchedule(
    val sqlQueriesService : SqlQueriesService,
    val contratoService : ContratoVendaFuturaService,
    val status : StatusContratoVendaFuturaService,
    val odbc : OdbcClient,
    val trava: br.andrew.sap.services.comercial.TravaContratoVendaFutura,
    @Value("\${venda-futura.adiantamento-item}") val itemConciliacaoVendaFutura : String,
    @Value("\${venda-futura.filiais:-2}") val filiais : List<Int>,
    @Value("\${venda-futura.sequencia_adiantamento}") val sequenceCode : Int,
    @Value("\${venda-futura.utilizacao.baixa:79}") val usage : Int,
    @Value("\${venda-futura.conta-controle}") val contaControle : String) {

    val logger: Logger = LoggerFactory.getLogger(ConcluiContratosSchedule::class.java)


    @Scheduled(fixedDelay = 30, timeUnit = TimeUnit.MINUTES)
    fun execute() {
        etapa("reabrir", ::reabrirContratosComEntregaDesfeita)
        etapa("concluir", ::atualizarStatusContratosFinanceiramenteConcluidos)
        etapa("marcar como entregues", ::atualizarStatusContratosEntregues)
    }

    /** Uma consulta que falha nao impede as outras etapas. */
    private fun etapa(nome: String, bloco: () -> Unit) = try { bloco() } catch (e: Exception) {
        logger.error("Contratos de venda futura a $nome: etapa interrompida", e)
    }

    /**
     * Volta para aberto o contrato entregue/concluido cuja devolucao ou cancelamento de nota
     * desfez parte das entregas (ver Contrato.statusRegredido). Roda antes das outras etapas: o
     * status so avancava, e um contrato concluido com mercadoria devolvida ficava concluido.
     * Candidato: todo entregue/concluido que ainda tem saldo a entregar, de qualquer data (contratos-com-saldo.sql).
     */
    private fun reabrirContratosComEntregaDesfeita() {
        odbc.consultar(SqlResource.carregar("odbc/contratos-com-saldo.sql"), emptyMap(), 1000).rows
            .map { it["DocEntry"].toString().toBigDecimal().intValueExact() }
            .forEach { docEntry ->
                emCadaContrato(docEntry) { verificar -> status.reabrirSeEntregaDesfeita(docEntry, HistoricoContratoService.SISTEMA, verificar = verificar) }
            }
    }

    /** A mesma consulta lista os candidatos e confere cada um dentro da trava. */
    internal fun atualizarStatusContratosFinanceiramenteConcluidos() {
        financeiramenteConcluidos(TODOS, 10000).map { it["docEntry"].toString().toBigDecimal().intValueExact() }.forEach { docEntry ->
            emCadaContrato(docEntry) { verificar ->
                val contrato : Contrato = contratoService.getById(docEntry).tryGetValue<Contrato>()
                val saldo = saldoFinanceiroAtual(docEntry) ?: return@emCadaContrato
                val entregas = status.entregas(contrato.DocEntry!!)
                if (contrato.U_status in setOf(Status.aberto, Status.entregue) &&
                    contrato.tudoEntregue(entregas) && saldo.cobre(contrato.total())) {
                    verificar()
                    atualizarStatus(contrato.DocEntry!!, Status.concluido, contrato.U_status)
                }
            }
        }
    }

    private fun financeiramenteConcluidos(contrato: Int, limite: Int) =
        odbc.consultar(SqlResource.carregar("odbc/contrato-financeiramente-concluido.sql"), mapOf("contrato" to contrato), limite).rows

    private fun atualizarStatusContratosEntregues() {
        var contratosIds : NextLink<DocEntry>? = null
        do {
            contratosIds = if(contratosIds == null)
                sqlQueriesService.execute("entrega-finalizada.sql")?.tryGetNextValues<DocEntry>()
            else
                sqlQueriesService.nextLink(contratosIds.nextLink)?.tryGetNextValues<DocEntry>()

            contratosIds?.content?.forEach {
                emCadaContrato(it.DocEntry) { verificar ->
                    val contrato : Contrato = contratoService.getById(it.DocEntry!!).tryGetValue<Contrato>()
                    val entregas = status.entregas(contrato.DocEntry!!)
                    if (contrato.U_status == Status.aberto && contrato.tudoEntregue(entregas)) {
                        verificar()
                        atualizarStatus(contrato.DocEntry!!, Status.entregue, contrato.U_status)
                    }
                }
            }
        }while (contratosIds?.hasNext() ?: false)
    }

    private fun atualizarStatus(docEntry: Int, novo: Status, anterior: Status) =
        status.atualizar(docEntry, novo, anterior, HistoricoContratoService.SISTEMA)

    /** Re-read after acquiring the lease: the list of candidates may be stale. */
    internal fun saldoFinanceiroAtual(docEntry: Int): SaldoFinanceiro? {
        val linhas = financeiramenteConcluidos(docEntry, 2)
        check(linhas.size <= 1) { "Mais de um saldo financeiro para o contrato $docEntry" }
        fun valor(campo: String) = linhas.singleOrNull()?.get(campo)?.toString()?.toBigDecimal()?.setScale(2, RoundingMode.HALF_UP)
        return valor("apropriado")?.let { SaldoFinanceiro(it, valor("perda") ?: BigDecimal.ZERO) }
    }

    /** Um contrato que falha nao impede os demais de serem processados nesta execucao. */
    internal fun emCadaContrato(docEntry: Int?, bloco: (verificar: () -> Unit) -> Unit) {
        try {
            requireNotNull(docEntry) { "Contrato sem DocEntry" }
            if (status.mantido(docEntry)) return
            trava.executar(docEntry, bloco)
        } catch (e: br.andrew.sap.services.comercial.ContratoOcupadoException) {
            logger.info("Contrato de venda futura [$docEntry] em uso por outra operacao; fica para a proxima execucao")
        } catch (e: Exception) {
            logger.error("Erro ao atualizar o status do contrato de venda futura [$docEntry]", e)
        }
    }

    companion object {
        /** Em contrato-financeiramente-concluido.sql, 0 = todos os contratos. */
        private const val TODOS = 0
    }
}

/** [perda]: diferenca absorvida e ja lancada como perda nas baixas com spread do contrato. */
internal data class SaldoFinanceiro(val apropriado: BigDecimal, val perda: BigDecimal) {
    /** Falta so ate a perda lancada. Apropriado acima do total nunca conclui: a sobra e do cliente. */
    fun cobre(total: BigDecimal): Boolean = (total - apropriado).let { it.signum() >= 0 && it <= perda }
}

class Soma(var soma : BigDecimal?){

}
