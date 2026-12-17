package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.time.LocalDate

/** Reads the persisted field from HANA, independently of Service Layer metadata. */
@Service
class VencimentosOriginaisService(private val odbc: OdbcClient) {
    private val sql by lazy { SqlResource.carregar("odbc/troca-vencimento-original.sql") }

    fun consultar(docEntries: List<Int>): Map<Int, LocalDate?> = docEntries.associateWith { id ->
        val row = odbc.consultar(sql, mapOf("docEntry" to id), 2).rows.singleOrNull()
            ?: throw IllegalStateException("Adiantamento $id nao encontrado no HANA")
        check(row.containsKey("original")) { "Vencimento original ausente na resposta do HANA" }
        row["original"]?.let { LocalDate.parse(it.toString().take(10)) }
    }
}
