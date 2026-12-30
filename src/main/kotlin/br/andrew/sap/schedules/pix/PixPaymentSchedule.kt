package br.andrew.sap.schedules.pix

import br.andrew.sap.model.dto.InstallmentPixConsulta
import br.andrew.sap.model.dto.PixConsultaIncompativelException
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.sap.documents.base.PixControleData
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.detalheFalhaPix
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

@Component
@ConditionalOnProperty(value = ["pix.schedule.enable"], havingValue = "true", matchIfMissing = false)
class PixPaymentSchedule(
    private val invoiceService: InvoiceService,
    private val downPaymentService: DownPaymentService,
    private val pixPaymentVerificationService: PixPaymentVerificationService,
    private val consultaFinal: ConsultaFinalPix,
    private val travas: TravaContratoVendaFutura,
    @Value("\${pix.schedule.consulta-interval-minutes:60}") private val consultaIntervaloMinutos: Long
) {

    private var cursorNota = 0 to 0
    private var cursorAdiantamento = 0 to 0

    private fun proximoCursor(pagina: List<InstallmentPixConsulta>): Pair<Int, Int> =
        pagina.lastOrNull()?.let { (it.docEntry ?: 0) to (it.installmentId ?: 0) } ?: (0 to 0)

    private val logger: Logger = LoggerFactory.getLogger(PixPaymentSchedule::class.java)

    @Scheduled(fixedDelayString = "\${pix.schedule.delay-minutes:5}", timeUnit = TimeUnit.MINUTES)
    fun executeInvoice() {
        val agora = PixControleData.agora()
        invoiceService.getPixsGeradosParaConsulta(agora)
            .groupBy { it.docEntry }
            .forEach { (docEntry, installments) ->
                if(docEntry == null) {
                    return@forEach
                }
                try {
                    travas.executarPixNota(docEntry) {
                        processaInvoice(docEntry, installments.mapNotNull { it.installmentId }.toSet(), agora, it)
                    }
                } catch (_: ContratoOcupadoException) {
                    // A próxima rodada relê a parcela.
                } catch (t: Exception) {
                    logger.error("Erro ao consultar pix do documento {}: {}", docEntry, detalheFalhaPix(t))
                }
            }
    }

    @Scheduled(fixedDelayString = "\${pix.schedule.delay-minutes:5}", timeUnit = TimeUnit.MINUTES)
    fun executeAdiantamento() {
        val agora = PixControleData.agora()
        val parcelas = try {
            downPaymentService.getPixsGeradosParaConsulta(PixControleData.formatar(agora.truncatedTo(ChronoUnit.MINUTES)))
        } catch (e: PixConsultaIncompativelException) {
            logger.error(e.message)
            return
        }
        parcelas.groupBy { it.docEntry }
            .forEach { (docEntry, installments) ->
                if(docEntry == null) {
                    return@forEach
                }
                try {
                    val contrato = installments.first().contrato?.takeIf { it > 0 }
                    val ids = installments.mapNotNull { it.installmentId }.toSet()
                    val pedido = installments.first().pedido
                    travas.executarPixAdiantamento(docEntry, pedido, contrato) {
                        processaAdiantamento(docEntry, ids, agora, contrato, pedido, it)
                    }
                } catch (_: ContratoOcupadoException) {
                    // A próxima rodada relê a parcela.
                } catch (t: Exception) {
                    logger.error("Erro ao consultar pix do adiantamento {}: {}", docEntry, detalheFalhaPix(t))
                }
            }
    }

    @Scheduled(fixedDelayString = "\${pix.schedule.delay-minutes:5}", timeUnit = TimeUnit.MINUTES)
    fun executeConsultaFinalInvoice() {
        val agora = PixControleData.agora()
        val pagina = invoiceService.getPixsParaConsultaFinal(PixControleData.formatar(agora), cursorNota.first, cursorNota.second)
        cursorNota = proximoCursor(pagina)
        consultaPagina(pagina, agora, nota = true,
            { invoiceService.getById(it).tryGetValue<Invoice>() }, invoiceService::updatePixInstallments)
    }

    @Scheduled(fixedDelayString = "\${pix.schedule.delay-minutes:5}", timeUnit = TimeUnit.MINUTES)
    fun executeConsultaFinalAdiantamento() {
        val agora = PixControleData.agora()
        val pagina = downPaymentService.getPixsParaConsultaFinal(PixControleData.formatar(agora),
            cursorAdiantamento.first, cursorAdiantamento.second)
        cursorAdiantamento = proximoCursor(pagina)
        consultaPagina(pagina, agora, nota = false,
            { downPaymentService.getById(it).tryGetValue<DownPayment>() },
            downPaymentService::updatePixInstallments)
    }

    private fun consultaPagina(
        pagina: List<InstallmentPixConsulta>,
        agora: OffsetDateTime,
        nota: Boolean,
        buscar: (Int) -> Document?,
        gravar: (Int, List<Installment>) -> Unit
    ) {
        for ((docEntry, linhas) in pagina.groupBy { it.docEntry }) {
            if (docEntry == null) continue
            try {
                val contrato = linhas.first().contrato?.takeIf { it > 0 }
                val ids = linhas.mapNotNull { it.installmentId }.toSet()
                val conferir: (() -> Unit) -> Unit = conferir@{ verificar ->
                    val documento = buscar(docEntry) ?: return@conferir
                    if (!nota && documento.U_venda_futura != contrato) {
                        logger.warn("Consulta final PIX do adiantamento {} adiada: vínculo do contrato mudou entre a seleção e a leitura",
                            docEntry)
                        return@conferir
                    }
                    documento.documentInstallments.orEmpty().filter { it.InstallmentId in ids }.forEach { parcela ->
                        consultaFinal.conferir(documento, parcela, agora) {
                            verificar()
                            gravar(docEntry, listOf(it))
                        }
                    }
                }
                if (nota) travas.executarPixNota(docEntry, conferir)
                else if (contrato != null) travas.executar(contrato, conferir)
            } catch (_: ContratoOcupadoException) {
                // A próxima rodada relê a parcela.
            } catch (e: Exception) {
                logger.error("Falha ao processar consulta final PIX do documento {}: {}", docEntry, detalheFalhaPix(e))
            }
        }
    }

    private fun processaInvoice(docEntry: Int, installmentsIds: Set<Int>, agora: OffsetDateTime, verificar: () -> Unit) {
        val invoice = invoiceService.getById(docEntry).tryGetValue<Invoice>()
        val parcelasElegiveis = invoice.documentInstallments
            ?.filter { it.InstallmentId != null && installmentsIds.contains(it.InstallmentId) }
            ?.filter { it.podeConsultarPixPagamento(agora) }
            ?: listOf()

        if(parcelasElegiveis.isEmpty()) {
            return
        }

        verificar()
        parcelasElegiveis.forEach { it.registrarConsultaPix(consultaIntervaloMinutos, agora) }
        invoiceService.updatePixInstallments(
            invoice.docEntry ?: throw Exception("DocEntry da invoice nao pode ser nulo"),
            parcelasElegiveis
        )
        parcelasElegiveis.forEach { installment ->
            try {
                verificar()
                val resultado = pixPaymentVerificationService.baixarSePago(invoice, installment,
                    pixPaymentVerificationService.consultar(invoice, installment))
                consultaFinal.concluirManual(invoice, installment, resultado) {
                    verificar()
                    invoiceService.updatePixInstallments(docEntry, listOf(it))
                }
            } catch (t: Exception) {
                logger.error(
                    "Erro ao verificar pix {} da parcela {} do documento {}: {}",
                    installment.U_pix_reference,
                    installment.InstallmentId,
                    docEntry,
                    detalheFalhaPix(t)
                )
            }
        }
    }

    private fun processaAdiantamento(
        docEntry: Int, installmentsIds: Set<Int>, agora: OffsetDateTime, contrato: Int?, pedido: Int?, verificar: () -> Unit
    ) {
        val downPayment = downPaymentService.getById(docEntry).tryGetValue<DownPayment>()
        val pedidoAtual = downPayment.U_TX_DocEntryRef?.takeIf {
            downPayment.U_TX_DocTypeRef == br.andrew.sap.model.sap.documents.DocumentTypes.oOrders.value
        }
        if (downPayment.U_venda_futura?.takeIf { it > 0 } != contrato || pedidoAtual != pedido) {
            logger.warn("Consulta PIX do adiantamento {} adiada: vínculo do contrato ou pedido mudou entre a seleção e a leitura",
                docEntry)
            return
        }
        val parcelasElegiveis = downPayment.documentInstallments
            ?.filter { it.InstallmentId != null && installmentsIds.contains(it.InstallmentId) }
            ?.filter { it.podeConsultarPixPagamento(agora) }
            ?: listOf()

        if(parcelasElegiveis.isEmpty()) {
            return
        }

        if (consultaFinal.recebidoAMao(downPayment, parcelasElegiveis, agora) {
                verificar()
                downPaymentService.updatePixInstallments(docEntry, listOf(it))
            }) return

        verificar()
        parcelasElegiveis.forEach { it.registrarConsultaPix(consultaIntervaloMinutos, agora) }
        downPaymentService.updatePixInstallments(
            downPayment.docEntry ?: throw Exception("DocEntry do adiantamento nao pode ser nulo"),
            parcelasElegiveis
        )
        parcelasElegiveis.forEach { installment ->
            try {
                verificar()
                val resultado = pixPaymentVerificationService.baixarSePago(downPayment, installment,
                    pixPaymentVerificationService.consultar(downPayment, installment))
                consultaFinal.concluirManual(downPayment, installment, resultado) {
                    verificar()
                    downPaymentService.updatePixInstallments(docEntry, listOf(it))
                }
            } catch (t: Exception) {
                logger.error(
                    "Erro ao verificar pix {} da parcela {} do adiantamento {}: {}",
                    installment.U_pix_reference,
                    installment.InstallmentId,
                    docEntry,
                    detalheFalhaPix(t)
                )
            }
        }
    }
}
