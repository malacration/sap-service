package br.andrew.sap.model.sap.documents.base

import com.fasterxml.jackson.annotation.JsonProperty

/**
 * Despesa adicional de uma linha vinculada a despesa da linha do documento base ([grupo] = GroupNum dela). Com o vinculo o
 * SAP traz sozinho o codigo de imposto e o centro de custo (conferido em HMG 2026-12-22).
 */
class DespesaLinha(
    @get:JsonProperty("ExpenseCode") val codigo: Int,
    @get:JsonProperty("LineTotal") val valor: Double,
    @get:JsonProperty("BaseGroup") val grupo: Int,
)
