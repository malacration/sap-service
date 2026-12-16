package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import com.fasterxml.jackson.annotation.JsonIgnoreProperties

@JsonIgnoreProperties(ignoreUnknown = true)
data class TipoAdiantamentoSap(val DownPaymentType: String? = null)

/** Read the SAP response, not DownPayment's hardcoded creation-time default; missing data blocks. */
fun adiantamentoEhFatura(odata: OData): Boolean =
    odata.tryGetValue<TipoAdiantamentoSap>().DownPaymentType == "dptInvoice"
