package br.andrew.sap.services.comercial.troca

import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.time.LocalDate

/** Reads the persisted field from HANA, independently of Service Layer metadata. */
@Service
class VencimentosOriginaisService(private val odbc: OdbcClient, private val env: SapEnvrioment) {
    private val sql by lazy {
        val schema = env.companyDB.replace("\"", "\"\"")
        require(schema.isNotBlank()) { "CompanyDB do Service Layer nao configurado" }
        SqlResource.carregar("odbc/troca-vencimento-original.sql").replace("{{companyDb}}", "\"$schema\"")
    }

    data class DocumentoHana(val docEntry: Int, val cardCode: String, val docTotal: java.math.BigDecimal,
                             val docDueDate: LocalDate, val bplId: Int?, val original: LocalDate?)

    fun consultar(docEntries: List<Int>): Map<Int, DocumentoHana> = docEntries.associateWith { id ->
        val row = odbc.consultar(sql, mapOf("docEntry" to id), 2).rows.singleOrNull()
            ?: throw IllegalStateException("Adiantamento $id nao encontrado no HANA")
        fun obrigatorio(nome: String) = row[nome]?.toString() ?: throw IllegalStateException("Coluna $nome ausente para ODPI $id")
        val schemaAtual = obrigatorio("currentSchema")
        check(schemaAtual.equals(env.companyDB, ignoreCase = true)) {
            "Schema HANA $schemaAtual difere do CompanyDB do Service Layer ${env.companyDB}"
        }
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
