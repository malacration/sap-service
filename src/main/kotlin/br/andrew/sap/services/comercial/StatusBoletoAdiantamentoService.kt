package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service

data class StatusBoletoAdiantamento(val nossoNumero: String?, val status: String?)

@Service
class StatusBoletoAdiantamentoService(private val odbc: OdbcClient) {
    /** Failure or truncation must propagate: an unavailable check is not evidence of cancellation. */
    fun consultar(docEntry: Int): List<StatusBoletoAdiantamento> =
        odbc.consultar(SqlResource.carregar("odbc/adiantamento-bankplus-status.sql"), mapOf("docEntry" to docEntry), 1000)
            .rows.map { StatusBoletoAdiantamento(it["NossoNumero"]?.toString(), it["Status"]?.toString()) }
}
