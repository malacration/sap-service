package br.andrew.sap.integration

import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Order
import br.andrew.sap.infrastructure.odata.OrderBy
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.comercial.DebOrCredt
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.journal.JournalEntriesService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.LocalDate

/**
 * Ensaio (nao e teste de regressao): como estornar um lancamento contabil antigo na data do dia,
 * ja que JournalEntries/Cancel ignora a data enviada. Escreve no HOMOLOG somente lancamentos de
 * R$ 0,01 marcados CODX-STORNO, com as mesmas pernas de uma reclassificacao (parceiro na conta
 * controle da venda futura e na conta do cliente). Imprime o que o SAP gravou; nao afirma nada.
 * Rodar: RUN_SAP_HMG_WRITE=1 ./gradlew test --tests '*EstornoLancamentoDataHomologacaoIT'
 */
@SpringBootTest(properties = ["jobs.scheduling.enabled=false", "sql=false"])
@TestPropertySource(locations = ["file:src/main/resources/application.properties"])
@EnabledIfEnvironmentVariable(named = "RUN_SAP_HMG_WRITE", matches = "1")
class EstornoLancamentoDataHomologacaoIT {

    @MockitoBean lateinit var bankplus: BankPlusService
    @Autowired lateinit var lancamentos: JournalEntriesService
    @Autowired lateinit var adiantamentos: DownPaymentService
    @Autowired lateinit var reconciliacoes: InternalReconciliationsService
    @Value("\${sap.service.layer.companyDB}") lateinit var empresa: String
    @Value("\${venda-futura.conta-controle}") lateinit var contaControle: String

    private val dataOrigem = "2026-10-15"
    private val hoje = LocalDate.now().toString()

    @BeforeEach
    fun soHomolog() = require(empresa == "HOMOLOG") { "Este teste escreve no SAP: aceita somente HOMOLOG, veio $empresa" }

    private fun boleto(): Document =
        adiantamentos.get(Filter(Predicate("U_venda_futura", 0, Condicao.GREAT)), OrderBy("DocEntry", Order.DESC))
            .tryGetValues<Document>().first { it.controlAccount != null }

    /** Mesmas pernas de uma reclassificacao: credito na conta do cliente, debito na conta controle VF. */
    private fun cria(ref: String, data: String, inverte: Boolean = false): JournalEntry {
        val b = boleto()
        val filial = b.getBPL_IDAssignedToInvoice().toInt()
        val (debCli, credCli) = if (inverte) 0.01 to 0.0 else 0.0 to 0.01
        val linhas = listOf(
            JournalEntryLines(b.controlAccount!!, debCli, credCli, filial).also { it.ShortName = b.CardCode },
            JournalEntryLines(contaControle, credCli, debCli, filial).also { it.ShortName = b.CardCode },
        )
        val je = JournalEntry(linhas, "CODX-STORNO $ref").also { it.ReferenceDate = data; it.taxDate = data; it.Reference = ref }
        val jdt = lancamentos.save(je).tryGetValue<JournalEntry>().JdtNum!!
        return lancamentos.getById(jdt).tryGetValue<JournalEntry>()
    }

    private fun mostra(rotulo: String, jdt: Int) {
        val raw = lancamentos.getById(jdt)
        val campos = raw.filterKeys { k -> listOf("JdtNum", "ReferenceDate", "DueDate", "TaxDate", "Reference", "Memo", "UseAutoStorno",
            "StornoDate", "Original", "OriginalJournal", "StornoToTransaction", "ReversalDate").any { k.equals(it, true) } || k.contains("Storno", true) }
        println("HOMOLOG $rotulo $jdt -> $campos")
    }

    private fun estornosDe(ref: String, original: Int): List<Int> =
        lancamentos.get(Filter(Predicate("Reference", ref, Condicao.EQUAL)), OrderBy("JdtNum", Order.ASC))
            .tryGetValues<JournalEntry>().mapNotNull { it.JdtNum }.filter { it != original }

    @Test
    fun `A - marca estorno automatico na data de hoje e cancela`() {
        val ref = "CSA${System.currentTimeMillis() % 1_000_000}"
        val a = cria(ref, dataOrigem).JdtNum!!
        mostra("A original", a)
        val patch = runCatching { lancamentos.update(mapOf("UseAutoStorno" to "tYES", "StornoDate" to hoje), a.toString()) }
        println("HOMOLOG A PATCH UseAutoStorno/StornoDate=$hoje -> ${patch.exceptionOrNull()?.message ?: "aceito"}")
        mostra("A apos PATCH", a)
        println("HOMOLOG A estornos antes do Cancel: ${estornosDe(ref, a)}")
        val cancel = runCatching { lancamentos.cancel(a.toString()) }
        println("HOMOLOG A Cancel -> ${cancel.exceptionOrNull()?.message ?: "aceito"}")
        estornosDe(ref, a).forEach { mostra("A estorno", it) }
    }

    /** Limpa um lancamento do ensaio A: desmarca o estorno automatico e cancela (net zero, data original). */
    @Test
    @EnabledIfEnvironmentVariable(named = "LIMPAR_JDT", matches = "\\d+")
    fun `limpa lancamento do ensaio A`() {
        val jdt = System.getenv("LIMPAR_JDT")
        lancamentos.update(mapOf("UseAutoStorno" to "tNO"), jdt)
        lancamentos.cancel(jdt)
        mostra("limpo", jdt.toInt())
    }

    private fun metadata(): String = lancamentos.getRestTemplate().exchange(
        org.springframework.http.RequestEntity.get(lancamentos.getHost() + "/b1s/v1/\$metadata")
            .header("cookie", lancamentos.session().cookieHeader()).build(), String::class.java).body!!

    private fun post(path: String, corpo: String): String = runCatching {
        lancamentos.getRestTemplate().exchange(
            org.springframework.http.RequestEntity.post(lancamentos.getHost() + "/b1s/v1/$path")
                .header("cookie", lancamentos.session().cookieHeader())
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(corpo), String::class.java)
        "aceito"
    }.getOrElse { it.message ?: it.toString() }

    /** Quais parametros o cancelamento de conciliacao aceita e se algum define a data. */
    @Test
    @EnabledIfEnvironmentVariable(named = "CANCELAR_RECON", matches = "\\d+")
    fun `C - cancelamento de conciliacao com data`() {
        val md = metadata()
        Regex("""<(ComplexType|EntityType) Name="InternalReconciliation(Params|s)?"[\s\S]*?</\1>""").findAll(md)
            .forEach { println("HOMOLOG metadata ${it.value.replace(Regex("\\s+"), " ")}") }
        Regex("""<Action Name="InternalReconciliationsService_Cancel"[\s\S]*?</Action>""").find(md)
            ?.let { println("HOMOLOG metadata ${it.value.replace(Regex("\\s+"), " ")}") }
        Regex("""EntitySet Name="([A-Za-z]*Period[A-Za-z]*)"""").findAll(md).forEach { println("HOMOLOG entityset ${it.groupValues[1]}") }
        Regex("""<EntityType Name="(FinancePeriod|PostingPeriod)"[\s\S]*?</EntityType>""").findAll(md)
            .forEach { println("HOMOLOG metadata ${it.value.replace(Regex("\\s+"), " ").take(1500)}") }
        val recon = System.getenv("CANCELAR_RECON")
        val r = post("InternalReconciliationsService_Cancel",
            """{"InternalReconciliationParams":{"ReconNum":$recon,"CancelDate":"$hoje"}}""")
        println("HOMOLOG cancel recon $recon com CancelDate=$hoje -> $r")
    }

    /**
     * Conciliacao VFEC real do HOMOLOG em periodo fechado (502601, 28/08/2026, sem lancamento):
     * cancela pela API e refaz com as mesmas linhas - primeiro na data original, senao hoje.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RECON_PERIODO_FECHADO", matches = "502601")
    fun `D - cancela conciliacao de periodo fechado e refaz`() {
        println("HOMOLOG D cancel 502601 -> " +
            post("InternalReconciliationsService_Cancel", """{"InternalReconciliationParams":{"ReconNum":502601}}"""))
        fun refaz(data: String) = post("InternalReconciliations", """{"ReconDate":"$data","CardOrAccount":"coaCard",
            "InternalReconciliationOpenTransRows":[
              {"Selected":"tYES","ShortName":"CLI0006186","TransId":1321019,"TransRowId":0,"CreditOrDebit":"codCredit","ReconcileAmount":2907.51},
              {"Selected":"tYES","ShortName":"CLI0006186","TransId":1487685,"TransRowId":1,"CreditOrDebit":"codDebit","ReconcileAmount":2907.51}]}""")
        val original = refaz("2026-08-28")
        println("HOMOLOG D refaz com data 2026-08-28 -> $original")
        if (original != "aceito") println("HOMOLOG D refaz com data $hoje -> ${refaz(hoje)}")
    }

    @Test
    fun `B - reversao manual na data de hoje conciliada com o original`() {
        val ref = "CSB${System.currentTimeMillis() % 1_000_000}"
        val original = cria(ref, dataOrigem)
        val reversao = cria(ref, hoje, inverte = true)
        mostra("B original", original.JdtNum!!)
        mostra("B reversao", reversao.JdtNum!!)
        //uma reconciliacao por conta: cada perna do original contra a perna inversa da reversao
        original.journalEntryLines.forEach { linha ->
            val par = reversao.journalEntryLines.first { it.AccountCode == linha.AccountCode }
            val (deb, cred) = if (linha.debit > 0) (original to linha) to (reversao to par) else (reversao to par) to (original to linha)
            val debRows = deb.first.getReconciliationRows(DebOrCredt.Debit).filter { it.transRowId() == deb.second.Line_ID }
            val credRows = cred.first.getReconciliationRows(DebOrCredt.Credt).filter { it.transRowId() == cred.second.Line_ID }
            val r = runCatching { reconciliacoes.save(InternalReconciliationsBuilder(debRows, credRows).build()) }
            println("HOMOLOG B reconciliacao conta ${linha.AccountCode} -> ${r.exceptionOrNull()?.message ?: r.getOrNull()?.get("ReconNum")}")
        }
    }
}
