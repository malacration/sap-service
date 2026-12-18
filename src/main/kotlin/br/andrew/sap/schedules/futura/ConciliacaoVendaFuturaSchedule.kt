package br.andrew.sap.schedules.futura

import JournalEntry
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.EntregaJaApropriadaException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit


@Component
@Profile("!test")
@ConditionalOnProperty(value = [
    "venda-futura.adiantamento-item",
    "venda-futura.conta-controle"], matchIfMissing = false)
class ConciliacaoVendaFuturaSchedule(
    val journalEntriesService : JournalEntriesService,
    val inoviceService : InvoiceService,
    val sobraAdiantamentoService: SobraAdiantamentoVendaFuturaService,
    @Value("\${venda-futura.filiais:-2}") val filiais : List<Int>) {

    val logger: Logger = LoggerFactory.getLogger(ConciliacaoVendaFuturaSchedule::class.java)


    /**
     * Trava do contrato (a mesma da devolucao do portal). Opcional so para os testes que montam o
     * schedule na mao.
     */
    @Autowired(required = false)
    var trava: TravaContratoVendaFutura? = null

    /**
     * Apropria sob a trava do contrato, sem esperar: contrato ocupado fica para a proxima rodada. A
     * devolucao do portal desfaz a apropriacao e reapropria o saldo dentro da mesma trava; sem ela, o
     * schedule podia entregar o adiantamento liberado a outra nota no meio da operacao.
     *
     * A nota e o VFET foram lidos antes da trava: dentro dela confere de novo. Uma devolucao que terminou
     * nesse intervalo marca a nota (U_vf_estornada) e pode ter deixado o VFET sem apropriacao, e apropriar
     * o total aqui consumiria o adiantamento da mercadoria devolvida.
     */
    internal fun apropriarNaTrava(invoice: Invoice, journalReclassificado: JournalEntry) {
        val contrato = invoice.U_venda_futura
        val trava = this.trava
        if (trava == null || contrato == null) {
            sobraAdiantamentoService.apropriar(invoice, journalReclassificado)
            return
        }
        try {
            trava.executar(contrato) { verificar ->
                val atual = inoviceService.getById(invoice.docEntry!!).tryGetValue<Invoice>()
                if (atual.U_vf_estornada == 1) {
                    logger.info("Entrega NF {} do contrato [{}] teve devolucao enquanto aguardava; apropriacao automatica nao feita",
                        invoice.docNum, contrato)
                    return@executar
                }
                val lancamento = journalEntriesService.getById(journalReclassificado.JdtNum!!).tryGetValue<JournalEntry>()
                if (lancamento.TransactionCode != TransactionCodeTypes.VFET.toString()) {
                    logger.info("Reclassificacao {} da NF {} deixou de ser VFET ({}); apropriacao automatica nao feita",
                        journalReclassificado.JdtNum, invoice.docNum, lancamento.TransactionCode)
                    return@executar
                }
                verificar()
                sobraAdiantamentoService.apropriar(atual, journalReclassificado)
            }
        } catch (e: ContratoOcupadoException) {
            logger.debug("Contrato {} ocupado; apropriacao da NF {} fica para a proxima rodada", contrato, invoice.docNum)
        }
    }

    @Scheduled(fixedDelay = 15, timeUnit = TimeUnit.MINUTES)
    fun execute() {
        val filterReclassificacaoEntrega = Filter(
            Predicate("TransactionCode", TransactionCodeTypes.VFET, Condicao.EQUAL),
            Predicate("TaxDate", "2024-12-04", Condicao.GREAT),
        )

        journalEntriesService.getAll(JournalEntry::class.java,filterReclassificacaoEntrega)
            .filter { filiais.contains(it.getFilial())}
            .forEach { journalReclassificado ->
                try {
                    val ref = journalReclassificado.Reference
                        ?.toIntOrNull()
                        ?: throw Exception("Nao tem numero de referencia. ${journalReclassificado.JdtNum}")
                    val invoiceFilter = Filter(
                        Predicate("U_venda_futura", 0, Condicao.GREAT),
                        Predicate("U_entrega_vf", "1", Condicao.EQUAL),
                        Predicate("DocNum", ref, Condicao.EQUAL)
                    )
                    // DocNum se repete entre series/filiais: so a nota cujo memo de reclassificacao e o
                    // deste lancamento e a entrega dele (mesma chave da trava no SAP).
                    inoviceService.get(invoiceFilter).tryGetValues<Invoice>()
                        .filter { memoReclassificacaoEntrega(it) == journalReclassificado.memo }
                        // nota com devolucao: apropriar o total consumiria adiantamento da mercadoria
                        // devolvida; o que sobrou da entrega e acertado na baixa manual
                        .filter { invoice ->
                            (invoice.U_vf_estornada != 1).also { if (!it)
                                logger.warn("Entrega NF ${invoice.docNum} do contrato [${invoice.U_venda_futura}] tem devolucao; apropriacao automatica nao feita") }
                        }
                        .forEach { invoice ->
                        // adiantamento que nao cobre a nota fica para a baixa com spread; sobra de
                        // centavos ate a tolerancia e absorvida como ganho
                        apropriarNaTrava(invoice, journalReclassificado)
                    }
                }catch (e : EntregaJaApropriadaException){
                    logger.warn("Reclassificacao sem apropriacao a fazer - estornar o lancamento a mais. {}", e.message)
                }catch (e : Exception){
                    logger.error("Erro no processamento da conciliação da venda futura! OJDT ${journalReclassificado.JdtNum}",e)
                }
        }
    }
}
