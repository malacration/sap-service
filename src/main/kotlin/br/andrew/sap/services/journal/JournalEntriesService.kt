package br.andrew.sap.services.journal

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.cadastro.SalePerson
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.abstracts.EntitiesService
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.io.InputStream
import java.text.SimpleDateFormat

@Service
class JournalEntriesService(env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService) :
        EntitiesService<JournalEntry>(env, restTemplate, authService) {

    override fun path(): String {
        return "/b1s/v1/JournalEntries"
    }

    fun readCsv(inputStream: InputStream): List<JournalEntry> {
        val reader = inputStream.bufferedReader()
        val header = reader.readLine()
        return reader.lineSequence()
            .filter { it.isNotBlank() }
            .map {
                val list = it.split(';', ignoreCase = false)
                JournalEntry(
                    list[0].trim().toInt(),
                    list[3].trim(),
                    list[4].trim(),
                    list[5].replace(",",".").toDouble(),
                    list[6]).also {
                        it.taxDate = SimpleDateFormat("yyy-MM-dd").format(SimpleDateFormat("dd/MM/yyy").parse(list[2]))
                        it.ReferenceDate = it.taxDate
                        it.costingCodes(list.getOrNull(7)?:"501",list[8].trim().replace(";",""))
                        it.Reference = list.getOrNull(9)
                        it.Reference2 = list.getOrNull(10)
                        it.Reference3 = list.getOrNull(11)
                }
            }.toList()
    }

    fun search(docEntry: Int): List<JournalEntry> {
        val filter = Filter(
            Predicate("JdtNum", docEntry,Condicao.EQUAL )
        )
        val result = get(filter)
        return result.tryGetValues<JournalEntry>()
    }

    //TODO Modificar isso
    fun getByDocEntry(docEntry: Int): JournalEntry?{
        val filter = Filter((mutableListOf(Predicate("JdtNum", docEntry, Condicao.EQUAL))))
        return get(filter).tryGetValues<JournalEntry>().firstOrNull()
    }

    fun updateMemoJournalEntry(JdtNum: Int, memo: String): OData?{
        val json = "{" +
                "\"Memo\": \"$memo\"," +
                "\"U_Atualizar_Observacao\": \"1\"" +
                "}"
        return update(json, JdtNum.toString() )
    }

    fun markMemoChecked(idJournal: Int): OData? {
        val json = "{" +
                "\"U_Atualizar_Observacao\": \"1\"" +
                "}"
        return update(json, idJournal.toString() )

    }

    /**
     * [comMemo]: tambem exige o mesmo Memo. A Reference costuma ser um DocNum, que se repete entre series e
     * filiais; sem o Memo, o lancamento de outro documento com o mesmo numero era devolvido e nada era gravado.
     */
    fun saveOrRecouverReference(entry: JournalEntry, comMemo: Boolean = false): JournalEntry {
        return if(entry.Reference != null){
            val filter = if(entry.TransactionCode == null)
                Filter(
                    Predicate("Reference", entry.Reference!!, Condicao.EQUAL),
                )
            else
                Filter(
                    Predicate("Reference", entry.Reference!!, Condicao.EQUAL),
                    Predicate("TransactionCode", entry.TransactionCode!!, Condicao.EQUAL),
                )
            if (comMemo) filter.propertie.add(Predicate("Memo", entry.memo, Condicao.EQUAL))
            get(filter).tryGetValues<JournalEntry>().firstOrNull() ?: save(entry).tryGetValue()
        }
        else
            save(entry).tryGetValue()

    }
}
