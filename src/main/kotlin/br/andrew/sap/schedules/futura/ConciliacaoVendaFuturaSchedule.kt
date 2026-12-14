package br.andrew.sap.schedules.futura

import JournalEntry
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.adiantamento.ApropriacaoAdiantamento
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.comercial.ApropriacaoVendaFuturaService
import br.andrew.sap.services.comercial.EntregaJaApropriadaException
import br.andrew.sap.services.documents.DownPaymentService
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
    val adiantamentoService : DownPaymentService,
    val journalEntriesService : JournalEntriesService,
    val inoviceService : InvoiceService,
    val apropriacaoVendaFuturaService: ApropriacaoVendaFuturaService,
    @Value("\${venda-futura.filiais:-2}") val filiais : List<Int>,
    @Value("\${venda-futura.conta-controle:}") val contaControle : String) {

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
                        .forEach { invoice ->
                        val adiantamentos = adiantamentoService.adiantamentosAbertos(invoice)
                        if (adiantamentos.isEmpty()) return@forEach
                        val lancamentos = apropriacaoVendaFuturaService.lancamentosAbertos(
                            invoice.docEntry ?: throw Exception("Nota de entrega sem DocEntry"))
                        val jdtNum = journalReclassificado.JdtNum ?: throw Exception("Lancamento sem JdtNum")
                        val bloqueio = ConciliacaoDevolucaoVf.bloqueioApropriacao(lancamentos, contaControle, jdtNum)
                        if (bloqueio != null) {
                            logger.info("NF {} do contrato [{}]: apropriacao adiada, {}", invoice.docNum, invoice.U_venda_futura, bloqueio)
                            return@forEach
                        }
                        val saldo = ConciliacaoDevolucaoVf.saldoVfet(lancamentos, contaControle, jdtNum)
                        val adiantamentosDisponiveis = ApropriacaoAdiantamento(invoice, adiantamentos, saldo).get()
                        if (adiantamentosDisponiveis.isNotEmpty()) {
                            apropriacaoVendaFuturaService.conciliar(
                                invoice, journalReclassificado, adiantamentosDisponiveis,
                                saldoPorLinha = ConciliacaoDevolucaoVf.saldoPorLinha(lancamentos, contaControle, jdtNum))
                        }
                    }
                }catch (e : EntregaJaApropriadaException){
                    logger.warn("Reclassificacao sem apropriacao a fazer - estornar o lancamento a mais. {}", e.message)
                }catch (e : Exception){
                    logger.error("Erro no processamento da conciliação da venda futura! OJDT ${journalReclassificado.JdtNum}",e)
                }
        }
    }
}
