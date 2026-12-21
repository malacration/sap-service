package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter

enum class ClasseAdiantamento { CANCELADO, DEVOLVIDO, APROPRIADO, PAGO, PARCIAL, ABERTO }

@JsonIgnoreProperties(ignoreUnknown = true)
data class AdiantamentoContrato(
    val DocEntry: Int,
    val DocNum: Int,
    val DocDueDate: String,
    val DocTotal: BigDecimal,
    val Cancelado: String,
    val DocStatus: String,
    val Pago: BigDecimal,
    val Apropriado: BigDecimal,
    val Devolvido: Int,
    val PagamentosInvalidos: Int = 0,
    val ApropriacoesInvalidas: Int = 0,
) {
    init {
        require(PagamentosInvalidos == 0) { "Pagamento sem valor para adiantamento $DocEntry" }
        require(ApropriacoesInvalidas == 0) { "Apropriacao sem valor para adiantamento $DocEntry" }
    }
    fun classe(): ClasseAdiantamento = when {
        Cancelado != "N" -> ClasseAdiantamento.CANCELADO
        Devolvido != 0 -> ClasseAdiantamento.DEVOLVIDO
        Apropriado > BigDecimal.ZERO -> ClasseAdiantamento.APROPRIADO
        Pago >= DocTotal.subtract(BigDecimal("0.01")) -> ClasseAdiantamento.PAGO
        Pago > BigDecimal.ZERO -> ClasseAdiantamento.PARCIAL
        else -> ClasseAdiantamento.ABERTO
    }

    /** SQLQueries may return the date as yyyyMMdd or as an ISO date-time. */
    fun vencimento(): LocalDate = dataSap(DocDueDate)

    fun valorConsiderado(): BigDecimal = when (classe()) {
        ClasseAdiantamento.CANCELADO -> BigDecimal.ZERO
        ClasseAdiantamento.DEVOLVIDO -> Pago
        else -> DocTotal
    }
}

/** Accepts both yyyyMMdd (SQLQueries) and ISO yyyy-MM-dd[...] (Service Layer / sap-odbc). */
fun dataSap(valor: String): LocalDate {
    val v = valor.trim()
    return if (v.length >= 8 && v.take(8).all { it.isDigit() }) LocalDate.parse(v.take(8), DateTimeFormatter.BASIC_ISO_DATE)
    else LocalDate.parse(v.take(10))
}

@Service
class AdiantamentoContratoService(private val odbc: OdbcClient) {
    private val mapper = JacksonMappers.kotlin()

    // sap-odbc, nao view: o SQLQueries do Service Layer recusa o CASE e as subconsultas desta consulta.
    fun classificar(idContrato: Int): List<AdiantamentoContrato> =
        odbc.consultar(SqlResource.carregar("odbc/adiantamentos-contrato-classificacao.sql"), mapOf("idContrato" to idContrato), 1000)
            .rows.map { mapper.convertValue(it, AdiantamentoContrato::class.java) }
}
