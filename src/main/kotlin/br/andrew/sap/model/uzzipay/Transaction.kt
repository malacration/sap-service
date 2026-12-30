package br.andrew.sap.model.uzzipay

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls

class Transaction(val txId : String) {
    @get:JsonIgnore
    var situacaoPagamentoInformada: Boolean = false
        private set

    @set:JsonSetter(nulls = Nulls.SKIP)
    var paid: Boolean = false
        set(value) {
            field = value
            situacaoPagamentoInformada = true
        }
    var receivedAmount : Double? = null
    var originalAmount : Double? = null
    var paymentDate : String? = null
    var paymentType : String? = null

    /** O que houve com a baixa no SAP numa consulta manual. Nulo = não se aplica. Nunca vem do banco. */
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    var situacaoBaixa: SituacaoBaixaPix? = null
}

enum class SituacaoBaixaPix { BAIXADO, CONCILIACAO_MANUAL, PENDENTE }
