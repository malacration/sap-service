package br.andrew.sap.services.comercial

import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service

data class StatusBoletoAdiantamento(val nossoNumero: String?, val status: String?)

class BoletoNaoVerificadoException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Bank boletos of an advance (ODPI). Failure or truncation must propagate: an unavailable check is not
 * evidence of cancellation.
 *
 * The SQL reads the BankPlus tables with DocType 203, which is not verified in HMG yet (plan R4). Zero
 * rows is therefore not taken as "no boleto": it is confirmed through the BankPlus REST API
 * (getBoletosBy, adiantamento). REST failure, or no BankPlus company for the branch, also propagates.
 */
@Service
class StatusBoletoAdiantamentoService(private val odbc: OdbcClient, private val bankplus: BankPlusService) {
    fun consultar(docEntry: Int, filial: Int): List<StatusBoletoAdiantamento> =
        consultarVarios(listOf(docEntry), filial).getValue(docEntry).getOrThrow()

    /** One SQL read for all of them. A BankPlus REST failure is the result of its own advance; an SQL failure throws. */
    fun consultarVarios(docEntries: List<Int>, filial: Int): Map<Int, Result<List<StatusBoletoAdiantamento>>> {
        if (docEntries.isEmpty()) return emptyMap()
        val linhas = odbc.consultar(SqlResource.carregar("odbc/adiantamento-bankplus-status.sql"), mapOf("docEntries" to docEntries), 1000)
            .rows.groupBy({ it["DocEntry"].toString().toBigDecimal().intValueExact() },
                { StatusBoletoAdiantamento(it["NossoNumero"]?.toString(), it["Status"]?.toString()) })
        return docEntries.associateWith { docEntry ->
            linhas[docEntry]?.let { Result.success(it) }
                ?: try { Result.success(pelaRest(docEntry, filial)) } catch (e: BoletoNaoVerificadoException) { Result.failure(e) }
        }
    }

    private fun pelaRest(docEntry: Int, filial: Int): List<StatusBoletoAdiantamento> =
        try {
            if (bankplus.getEmpresas(comPrazo = true).none { it.codigoDaFilial == filial.toString() })
                throw BoletoNaoVerificadoException("BankPlus sem empresa para a filial $filial")
            bankplus.getBoletosBy(filial.toString(), docEntry.toString(), OrigemBoletoEnum.adiantamento, comPrazo = true)
                .map { StatusBoletoAdiantamento(it.nossoNumero, it.statusDescricao) }
        } catch (e: BoletoNaoVerificadoException) {
            throw e
        } catch (e: Exception) {
            throw BoletoNaoVerificadoException("Não foi possível consultar o boleto do adiantamento $docEntry no BankPlus", e)
        }
}
