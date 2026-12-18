package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.time.LocalDate

/** Reads the persisted field from HANA, independently of Service Layer metadata. */
@Service
class VencimentosOriginaisService(private val odbc: OdbcClient) {
    private val sql by lazy { SqlResource.carregar("odbc/troca-vencimento-original.sql") }

    data class DocumentoHana(val docEntry: Int, val cardCode: String, val docTotal: java.math.BigDecimal,
                             val docDueDate: LocalDate, val bplId: Int?, val original: LocalDate?)

    fun consultar(docEntries: List<Int>): Map<Int, DocumentoHana> = docEntries.associateWith { id ->
        val row = odbc.consultar(sql, mapOf("docEntry" to id), 2).rows.singleOrNull()
            ?: throw IllegalStateException("Adiantamento $id nao encontrado no HANA")
        fun obrigatorio(nome: String) = row[nome]?.toString() ?: throw IllegalStateException("Coluna $nome ausente para ODPI $id")
        check(row.containsKey("original")) { "Vencimento original ausente na resposta do HANA" }
        DocumentoHana(
            docEntry = obrigatorio("docEntry").toInt(),
            cardCode = obrigatorio("cardCode"),
            docTotal = java.math.BigDecimal(obrigatorio("docTotal")),
            docDueDate = LocalDate.parse(obrigatorio("docDueDate").take(10)),
            bplId = row["bplId"]?.toString()?.toInt(),
            original = row["original"]?.let { LocalDate.parse(it.toString().take(10)) },
        )
    }
}
