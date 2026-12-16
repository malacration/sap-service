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
    fun consultar(docEntry: Int, filial: Int): List<StatusBoletoAdiantamento> {
        val linhas = odbc.consultar(SqlResource.carregar("odbc/adiantamento-bankplus-status.sql"), mapOf("docEntry" to docEntry), 1000)
            .rows.map { StatusBoletoAdiantamento(it["NossoNumero"]?.toString(), it["Status"]?.toString()) }
        if (linhas.isNotEmpty()) return linhas
        return try {
            if (bankplus.getEmpresas(comPrazo = true).none { it.codigoDaFilial == filial.toString() })
                throw BoletoNaoVerificadoException("BankPlus sem empresa para a filial $filial")
            bankplus.getBoletosBy(filial.toString(), docEntry.toString(), OrigemBoletoEnum.adiantamento, comPrazo = true)
                .map { StatusBoletoAdiantamento(it.nossoNumero, it.statusDescricao) }
        } catch (e: BoletoNaoVerificadoException) {
            throw e
        } catch (e: Exception) {
            throw BoletoNaoVerificadoException("Nao foi possivel consultar o boleto do adiantamento $docEntry no BankPlus", e)
        }
    }
}
