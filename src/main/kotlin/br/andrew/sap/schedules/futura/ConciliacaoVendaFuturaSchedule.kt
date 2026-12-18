package br.andrew.sap.schedules.futura

import JournalEntry
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.comercial.EntregaJaApropriadaException
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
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
                        sobraAdiantamentoService.apropriar(invoice, journalReclassificado)
                    }
                }catch (e : EntregaJaApropriadaException){
                    logger.warn("Reclassificacao sem apropriacao a fazer - estornar o lancamento a mais. {}", e.message)
                }catch (e : Exception){
                    logger.error("Erro no processamento da conciliação da venda futura! OJDT ${journalReclassificado.JdtNum}",e)
                }
        }
    }
}
