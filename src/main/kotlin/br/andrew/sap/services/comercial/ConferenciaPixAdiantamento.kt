package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import org.springframework.stereotype.Service

/**
 * Bank check of every PIX of an advance before it is returned (Devolver or replacement). Expiry alone
 * is not enough: a PIX paid seconds before expiry may not be settled in SAP yet, and once the advance
 * is returned the payment has nowhere to go ("invoice is already closed").
 *  - paid -> settled now (verificaPixEhBaixa) and the return is refused;
 *  - unpaid and still valid -> refused until it expires;
 *  - bank unreachable -> refused.
 */
@Service
class ConferenciaPixAdiantamento(private val pix: PixPaymentVerificationService) {
    fun conferir(adiantamento: DownPayment) {
        val comPix = adiantamento.documentInstallments.orEmpty().filter { !it.U_pix_reference.isNullOrBlank() }
        comPix.forEach { parcela ->
            val transacao = try { pix.verificaPixEhBaixa(adiantamento, parcela) } catch (e: Exception) {
                throw IllegalStateException("Nao foi possivel consultar o PIX do adiantamento Nº ${adiantamento.docNum}; tente de novo", e)
            }
            if (transacao.paid)
                throw IllegalStateException("O PIX do adiantamento Nº ${adiantamento.docNum} foi pago e acabou de ser baixado no SAP; " +
                    "o adiantamento nao foi devolvido")
        }
        if (temPixPotencialmenteValido(comPix))
            throw IllegalStateException("O adiantamento Nº ${adiantamento.docNum} tem PIX ainda valido; aguarde expirar")
    }
}
