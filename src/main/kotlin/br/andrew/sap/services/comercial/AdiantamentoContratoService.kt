package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.services.abstracts.SqlQueriesService
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.springframework.stereotype.Service
import java.math.BigDecimal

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

    fun valorConsiderado(): BigDecimal = when (classe()) {
        ClasseAdiantamento.CANCELADO -> BigDecimal.ZERO
        ClasseAdiantamento.DEVOLVIDO -> Pago
        else -> DocTotal
    }
}

@Service
class AdiantamentoContratoService(private val sql: SqlQueriesService) {
    fun classificar(idContrato: Int): List<AdiantamentoContrato> =
        sql.getAll("adiantamentos-contrato-classificacao.sql", listOf(Parameter("idContrato", idContrato)))
}
