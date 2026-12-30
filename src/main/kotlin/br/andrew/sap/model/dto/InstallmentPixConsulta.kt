package br.andrew.sap.model.dto

import br.andrew.sap.model.sap.documents.DocumentTypes
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

@JsonIgnoreProperties(ignoreUnknown = true)
data class InstallmentPixConsulta(
    @JsonProperty("DocEntry")
    val docEntry: Int?,
    @JsonProperty("InstallmentId")
    val installmentId: Int?,
    @JsonProperty("Contrato")
    val contrato: Int? = null,
    val documentoBase: Int? = null,
    val tipoDocumentoBase: Int? = null,
) {
    val pedido: Int?
        get() = documentoBase?.takeIf { tipoDocumentoBase == DocumentTypes.oOrders.value }

    companion object {
        private const val DOCUMENTO_BASE = "PixDocEntryBase"
        private const val TIPO_DOCUMENTO_BASE = "PixDocTypeBase"

        fun lerAdiantamento(linha: Map<String, Any?>, consulta: String): InstallmentPixConsulta {
            // Nulo é válido para um adiantamento avulso. Uma coluna ausente indica a versão antiga da consulta.
            val faltantes = listOf(DOCUMENTO_BASE, TIPO_DOCUMENTO_BASE).filterNot(linha::containsKey)
            if (faltantes.isNotEmpty()) throw PixConsultaIncompativelException(consulta, faltantes)
            return InstallmentPixConsulta(
                docEntry = inteiro(linha["DocEntry"]),
                installmentId = inteiro(linha["InstallmentId"]),
                contrato = inteiro(linha["Contrato"]),
                documentoBase = inteiro(linha[DOCUMENTO_BASE]),
                tipoDocumentoBase = inteiro(linha[TIPO_DOCUMENTO_BASE]),
            )
        }

        private fun inteiro(valor: Any?): Int? = valor?.toString()?.toBigDecimal()?.intValueExact()
    }
}

class PixConsultaIncompativelException(consulta: String, faltantes: List<String>) :
    IllegalStateException("SQLQuery $consulta incompatível. Faltam as colunas ${faltantes.joinToString()}. Atualize a consulta no SAP.")
