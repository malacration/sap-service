package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.UzziPayPixTokenException
import br.andrew.sap.services.uzzipay.UzziPayTokenException
import org.springframework.stereotype.Service

/**
 * Bank check of every PIX of an advance before it is returned (Devolver or replacement): a paid one may not
 * be settled in SAP yet, and once the advance is returned the payment has nowhere to go ("invoice is already closed").
 *  - paid -> settled now (verificaPixEhBaixa) and the return is refused;
 *  - unpaid -> allowed, even while still valid: a later payment goes to the manual reconciliation (user decision of 2026-12-28);
 *  - bank unreachable -> refused.
 */
@Service
class ConferenciaPixAdiantamento(private val pix: PixPaymentVerificationService) {
    private val logger = LoggerFactory.getLogger(ConferenciaPixAdiantamento::class.java)

    @Autowired
    lateinit var historico: HistoricoContratoService

    fun conferirSubstituicao(documento: Document, parcelas: List<Installment>) {
        for (parcela in parcelas) {
            val referencia = parcela.U_pix_reference?.takeIf { it.isNotBlank() } ?: continue
            val consulta = try {
                pix.consultar(documento, parcela)
            } catch (e: UzziPayTokenException) {
                throw UzziPayPixTokenException(e.status, verificandoPixAnterior = true)
            } catch (e: Exception) {
                logger.warn("Falha ao conferir PIX anterior {} no documento {}, parcela {}: {}",
                    referencia, documento.docEntry, parcela.InstallmentId, br.andrew.sap.services.uzzipay.detalheFalhaPix(e))
                throw IllegalStateException("Não foi possível confirmar o pagamento do PIX anterior no banco. Tente novamente.")
            }
            if (consulta.transaction.paid) {
                val resultado = pix.baixarSePago(documento, parcela, consulta)
                val mensagem = if (resultado == PixPaymentVerificationService.Resultado.BAIXADO)
                    "O PIX anterior já foi pago e baixado no SAP. Atualize o documento."
                else "O PIX anterior já foi pago. A conciliação precisa ser conferida pela equipe financeira."
                throw IllegalStateException(mensagem)
            }
            val tipo = if (documento is DownPayment) "ODPI" else "OINV"
            logger.info("PIX anterior {} conferido sem pagamento. Documento {} {}, parcela {}",
                referencia, tipo, documento.docEntry, parcela.InstallmentId)
            if (documento is DownPayment && (documento.U_venda_futura ?: 0) > 0) {
                historico.registrar(documento.U_venda_futura, TipoEventoContrato.PIX_ANTERIOR_CONFERIDO,
                    DocumentoEvento(tipo, documento.docEntry, documento.docNum?.toIntOrNull()),
                    detalhe = "Parcela ${parcela.InstallmentId}, referência anterior ${referencia}",
                    chave = "$tipo-${documento.docEntry}-${parcela.InstallmentId}-$referencia")
            }
        }
    }

    fun conferir(adiantamento: DownPayment) {
        val comPix = adiantamento.documentInstallments.orEmpty().filter { !it.U_pix_reference.isNullOrBlank() }
        comPix.forEach { parcela ->
            val transacao = try { pix.verificaPixEhBaixa(adiantamento, parcela) } catch (e: Exception) {
                throw IllegalStateException("Não foi possível consultar o PIX do adiantamento Nº ${adiantamento.docNum}; tente novamente", e)
            }
            if (transacao.paid)
                throw IllegalStateException("O PIX do adiantamento Nº ${adiantamento.docNum} foi pago; " +
                    "o adiantamento não foi devolvido")
        }
    }
}
