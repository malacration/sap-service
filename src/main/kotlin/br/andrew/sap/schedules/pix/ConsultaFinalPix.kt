package br.andrew.sap.schedules.pix

import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.detalheFalhaPix
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap

@Component
class ConsultaFinalPix(private val pix: PixPaymentVerificationService) {
    private val logger = LoggerFactory.getLogger(ConsultaFinalPix::class.java)

    /** Adiantamento e parcela: o último registro enviado ao SAP e quando. */
    private val enviados = ConcurrentHashMap<Pair<Int, Int?>, Pair<String, OffsetDateTime>>()

    /**
     * O financeiro já recebeu este valor à mão na nota: true = a rotina não consulta, não baixa e não devolve. Registra uma vez no campo
     * "Conciliacao manual do PIX" da parcela, sem mudar U_pix_consulta_final: cancelado o recebimento, o PIX volta para a rotina.
     * A parcela já em conciliação manual (M) guarda o motivo que o financeiro precisa ler: nela nada é escrito.
     */
    fun recebidoAMao(documento: DownPayment, parcelas: List<Installment>, agora: OffsetDateTime, gravar: (Installment) -> Unit): Boolean {
        val docEntry = documento.docEntry ?: return false
        val recebimento = pix.recebimentoManual(documento)
        parcelas.filter { it.U_pix_consulta_final != "M" }.forEach { parcela ->
            val registro = when {
                recebimento != null -> "$RECEBIDO_A_MAO Recebimento $recebimento feito à mão na nota do pedido, no mesmo valor. Fora da rotina do PIX."
                parcela.U_pix_conciliacao.orEmpty().startsWith(RECEBIDO_A_MAO) -> "A condição de recebido à mão deixou de valer. O PIX voltou para a rotina."
                else -> return@forEach
            }
            // A rotina roda a cada minuto: se o SAP recusar o registro, ou aceitar sem guardar, tenta de novo só depois de uma hora.
            val chave = docEntry to parcela.InstallmentId
            if (parcela.U_pix_conciliacao == registro ||
                enviados[chave]?.let { (texto, quando) -> texto == registro && quando.plusHours(1).isAfter(agora) } == true) return@forEach
            if (parcela.InstallmentId?.let { pix.emConciliacaoManual(docEntry, it) } == true) return@forEach
            parcela.U_pix_conciliacao = registro
            enviados[chave] = registro to agora
            try {
                gravar(parcela)
                logger.warn("PIX {} do adiantamento {}, parcela {}: {}", parcela.U_pix_reference, docEntry, parcela.InstallmentId, registro)
            } catch (e: ContratoOcupadoException) {
                enviados.remove(chave)
                throw e
            } catch (e: Exception) {
                logger.warn("Registro não gravado no PIX {} do adiantamento {}: {}. {}", parcela.U_pix_reference, docEntry, detalheFalhaPix(e), registro)
            }
        }
        return recebimento != null
    }

    fun conferir(
        documento: Document,
        parcela: Installment,
        agora: OffsetDateTime,
        gravar: (Installment) -> Unit
    ) {
        if (documento.Cancelled == Cancelled.tYES || documento.DocumentStatus != DocumentStatus.bost_Open ||
            parcela.Status == DocumentStatus.bost_Close || parcela.U_pix_reference.isNullOrBlank()
        ) return

        val limite = parcela.getPixConsultarAte() ?: return
        val estado = parcela.U_pix_consulta_final
        if (!agora.isAfter(limite) || estado == "C" || estado == "M") return
        val tentativa = estado?.toIntOrNull()?.coerceIn(0, 8) ?: if (estado == "R") 1 else 0
        if (tentativa > 0 && parcela.getPixProximaConsultaEm()?.isAfter(agora) == true) return

        // Uma marca em andamento sobrevive à queda do processo e volta à fila quando vencer.
        parcela.U_pix_consulta_final = (tentativa + 1).coerceAtMost(8).toString()
        parcela.registrarConsultaPix((15L shl tentativa).coerceAtMost(24 * 60L), agora)
        gravar(parcela)

        val resultado = try {
            pix.baixarSePago(documento, parcela, pix.consultar(documento, parcela))
        } catch (e: Exception) {
            logger.warn("Consulta ou baixa final PIX {} falhou para documento {}, parcela {}: {}",
                parcela.U_pix_reference, documento.docEntry, parcela.InstallmentId, detalheFalhaPix(e))
            return
        }
        if (concluirManual(documento, parcela, resultado, gravar)) return
        parcela.U_pix_consulta_final = "C"
        gravar(parcela)
    }

    /** Pago no banco e sem baixa possível: grava o estado final, que nenhuma rotina retoma, e avisa uma vez. */
    fun concluirManual(
        documento: Document,
        parcela: Installment,
        resultado: PixPaymentVerificationService.Resultado,
        gravar: (Installment) -> Unit
    ): Boolean {
        if (resultado != PixPaymentVerificationService.Resultado.CONCILIACAO_MANUAL) return false
        parcela.U_pix_consulta_final = "M"
        gravar(parcela)
        logger.warn("PIX {} do documento {} {}, parcela {}, espera conciliação manual. {}", parcela.U_pix_reference,
            if (documento is DownPayment) "ODPI" else "OINV", documento.docEntry, parcela.InstallmentId, parcela.U_pix_conciliacao)
        return true
    }

    private companion object {
        const val RECEBIDO_A_MAO = "[RECEBIDO-A-MAO]"
    }
}
