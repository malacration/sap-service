package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import com.fasterxml.jackson.annotation.JsonIgnoreProperties

@JsonIgnoreProperties(ignoreUnknown = true)
data class TipoAdiantamentoSap(val DownPaymentType: String? = null)

/**
 * Evidence that a down payment without DownPaymentType in the Service Layer response is an invoice:
 * only an invoice posts a journal entry (ODPI.TransId pointing to an existing OJDT row), and it must
 * also be paid (RCT2 check of the snapshot).
 */
data class EvidenciaFaturaAdiantamento(val transId: Int?, val lancamentoExiste: Boolean, val pago: Boolean)

/**
 * Read the SAP response, not DownPayment's hardcoded creation-time default.
 *  - DownPaymentType present: only dptInvoice passes;
 *  - absent (some localizations omit it): passes only with the journal-entry evidence, and only while
 *    `venda-futura.vinculo-adiantamento.tipo-fallback-lancamento` is on;
 *  - anything else blocks.
 */
fun adiantamentoEhFatura(odata: OData, evidencia: EvidenciaFaturaAdiantamento, fallbackLancamento: Boolean): Boolean =
    tipoAdiantamentoEhFatura(odata.tryGetValue<TipoAdiantamentoSap>().DownPaymentType, evidencia, fallbackLancamento)

fun tipoAdiantamentoEhFatura(tipo: String?, evidencia: EvidenciaFaturaAdiantamento, fallbackLancamento: Boolean): Boolean {
    if (!tipo.isNullOrBlank()) return tipo == "dptInvoice"
    if (!fallbackLancamento) return false
    return evidencia.transId != null && evidencia.lancamentoExiste && evidencia.pago
}
