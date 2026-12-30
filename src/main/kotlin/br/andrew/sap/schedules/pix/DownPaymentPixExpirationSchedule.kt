package br.andrew.sap.schedules.pix

import br.andrew.sap.model.dto.PixConsultaIncompativelException
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.sap.documents.base.PixControleData
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.DownPaymentService.AdiantamentoPixElegivel
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.detalheFalhaPix
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit.MINUTES
import java.util.concurrent.TimeUnit

@Component
@ConditionalOnProperty(value = ["pix.schedule.enable"], havingValue = "true", matchIfMissing = true)
class DownPaymentPixExpirationSchedule(
    private val downPaymentService: DownPaymentService,
    private val pixPaymentVerificationService: PixPaymentVerificationService,
    private val consultaFinal: ConsultaFinalPix,
    private val travas: TravaContratoVendaFutura
) {
    private val logger = LoggerFactory.getLogger(DownPaymentPixExpirationSchedule::class.java)

    @Scheduled(fixedDelayString = "\${pix.schedule.adiantamento-expirado-delay-minutes:1}", timeUnit = TimeUnit.MINUTES)
    fun execute() {
        val agora = PixControleData.agora()
        val vencidos = try {
            downPaymentService.getPixsVencidos(PixControleData.formatar(agora.truncatedTo(MINUTES)))
        } catch (e: PixConsultaIncompativelException) {
            logger.error(e.message)
            return
        }
        val semReferencia = try {
            downPaymentService.getPixsElegiveisEstorno(agora, semReferencia = true)
        } catch (e: Exception) {
            logger.error("Falha ao selecionar adiantamentos PIX sem referência: {}", detalheFalhaPix(e))
            emptyList()
        }
        semReferencia.forEach { processar(it, agora, semReferencia = true) }
        vencidos.groupBy { it.docEntry }
            .forEach { (docEntry, parcelas) ->
                if (docEntry != null) processar(AdiantamentoPixElegivel(docEntry, parcelas.first().pedido), agora, semReferencia = false)
            }
    }

    private fun processar(candidato: AdiantamentoPixElegivel, agora: OffsetDateTime, semReferencia: Boolean) {
        val docEntry = candidato.docEntry
        try {
            travas.executarPixAdiantamento(docEntry, candidato.pedido, null) { verificar ->
                val adiantamento = downPaymentService.getById(docEntry).tryGetValue<DownPayment>()
                if (!abertoNoMesmoPedido(adiantamento, candidato.pedido)) return@executarPixAdiantamento
                val podeEstornar = candidato in downPaymentService.getPixsElegiveisEstorno(agora, semReferencia, docEntry)
                if (!podeEstornar && semReferencia) return@executarPixAdiantamento
                val parcelasComPix = adiantamento.documentInstallments.orEmpty().filter { !it.U_pix_reference.isNullOrBlank() }
                if (semReferencia) {
                    if (parcelasComPix.isNotEmpty() || adiantamento.U_pix_expira_em.isNullOrBlank() ||
                        adiantamento.comments.orEmpty().contains("[PIX-REF:")) return@executarPixAdiantamento
                } else {
                    if (parcelasComPix.isEmpty() || parcelasComPix.any { it.getPixConsultarAte()?.isBefore(agora) == false }) {
                        return@executarPixAdiantamento
                    }
                    val gravar: (Installment) -> Unit = {
                        verificar()
                        downPaymentService.updatePixInstallments(docEntry, listOf(it))
                    }
                    if (consultaFinal.recebidoAMao(adiantamento, parcelasComPix, agora, gravar)) return@executarPixAdiantamento
                    if (!podeEstornar || parcelasComPix.any { it.U_pix_consulta_final == "M" }) {
                        // Pagamento, saque, recebimento ou PIX em conciliação manual impede o estorno, mas não a última consulta ao banco.
                        parcelasComPix.forEach { parcela ->
                            consultaFinal.conferir(adiantamento, parcela, agora, gravar)
                        }
                        return@executarPixAdiantamento
                    }
                    for (parcela in parcelasComPix) {
                        val resultado = pixPaymentVerificationService.baixarSePago(adiantamento, parcela,
                            pixPaymentVerificationService.consultar(adiantamento, parcela))
                        consultaFinal.concluirManual(adiantamento, parcela, resultado, gravar)
                        if (resultado != PixPaymentVerificationService.Resultado.SEM_PAGAMENTO) return@executarPixAdiantamento
                    }
                    val atualizado = downPaymentService.getById(docEntry).tryGetValue<DownPayment>()
                    val referencias = atualizado.documentInstallments.orEmpty()
                        .mapNotNull { it.U_pix_reference?.takeIf(String::isNotBlank) }.toSet()
                    if (!abertoNoMesmoPedido(atualizado, candidato.pedido) ||
                        referencias != parcelasComPix.mapNotNull { it.U_pix_reference }.toSet() ||
                        candidato !in downPaymentService.getPixsElegiveisEstorno(agora, semReferencia, docEntry)) {
                        return@executarPixAdiantamento
                    }
                }
                verificar()
                if (semReferencia) downPaymentService.estornarPorDevolucao(adiantamento, "Estorno automático de adiantamento PIX sem referência.")
                else downPaymentService.estornarPorDevolucao(adiantamento)
            }
        } catch (_: ContratoOcupadoException) {
            // A próxima rodada relê o documento.
        } catch (e: Exception) {
            logger.error("Falha ao estornar adiantamento PIX {}: {}", docEntry, detalheFalhaPix(e))
        }
    }

    private fun abertoNoMesmoPedido(adiantamento: DownPayment, pedido: Int?): Boolean =
        adiantamento.DocumentStatus == DocumentStatus.bost_Open && adiantamento.Cancelled != Cancelled.tYES &&
            (adiantamento.U_venda_futura ?: 0) == 0 &&
            adiantamento.U_TX_DocEntryRef?.takeIf { adiantamento.U_TX_DocTypeRef == DocumentTypes.oOrders.value } == pedido
}
