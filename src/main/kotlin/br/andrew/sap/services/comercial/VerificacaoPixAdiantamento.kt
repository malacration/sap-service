package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.sap.documents.base.PixControleData
import java.time.OffsetDateTime

/** An unparseable or missing expiration cannot prove that a referenced PIX has expired. */
fun temPixPotencialmenteValido(parcelas: List<Installment>, agora: OffsetDateTime = PixControleData.agora()): Boolean =
    parcelas.any { parcela ->
        if (parcela.U_pix_reference.isNullOrBlank()) false
        else parcela.getPixConsultarAte()?.let { !agora.isAfter(it) } ?: true
    }
