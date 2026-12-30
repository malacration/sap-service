package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.math.BigDecimal

data class BoletoBanco(
    val id: Long,
    val adiantamento: Int,
    val adiantamentoNum: Int?,
    val parcela: Int?,
    val nossoNumero: String?,
    val vencimento: String?,
    val valor: BigDecimal?,
    val status: String?,
    val situacao: String?,
    val ocorrencia: String?,
    val adiantamentoDesfeito: Boolean,
) {
    /** Adiantamento ja devolvido/cancelado no SAP com o boleto ainda no banco: o cliente pode pagar o que nao deve. */
    val alerta: Boolean get() = adiantamentoDesfeito && status?.trim()?.equals("Cancelado", true) != true
}

/** Boletos do banco (BankPlus) dos adiantamentos do contrato; o titulo no SAP e o adiantamento. ClickUp 17tvzmv0bkz. */
@Service
class BoletoBancoContratoService(private val odbc: OdbcClient) {
    fun listar(contrato: Int): List<BoletoBanco> =
        odbc.consultar(SqlResource.carregar("odbc/contrato-boletos-banco.sql"), mapOf("contrato" to contrato), 500).rows.map {
            BoletoBanco(
                id = it["Id"].toString().toBigDecimal().toLong(),
                adiantamento = it["Adiantamento"].toString().toBigDecimal().intValueExact(),
                adiantamentoNum = it["AdiantamentoNum"]?.toString()?.toBigDecimal()?.intValueExact(),
                parcela = it["Parcela"]?.toString()?.toBigDecimal()?.intValueExact(),
                nossoNumero = it["NossoNumero"]?.toString(),
                vencimento = it["Vencimento"]?.toString()?.take(10),
                valor = it["Valor"]?.toString()?.toBigDecimal(),
                status = it["Status"]?.toString(),
                situacao = it["Situacao"]?.toString(),
                ocorrencia = it["Ocorrencia"]?.toString()?.take(10),
                adiantamentoDesfeito = it["AdiantamentoDesfeito"] == "S",
            )
        }
}
