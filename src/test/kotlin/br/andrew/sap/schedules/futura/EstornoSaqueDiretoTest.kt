package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.nio.file.Path

/** Contrato 745: a NF 77010 sacou o adiantamento direto (total 0) e a ORIN 3231 o devolveu (RIN9). Nao ha VFET. */
class EstornoSaqueDiretoTest {
    private val creditNotes = mock<CreditNotesService>()
    private val invoices = mock<InvoiceService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val conciliacao = mock<ConciliacaoDevolucaoEntregaService>()
    private val odbc = mock<OdbcClient>()
    private val schedule = ReclassificacaoEntregaVendaFuturaSchedule(
        mock(), mock(), mock(), mock(), creditNotes, mock(), invoices, mock(), estorno, odbc, mock(),
        listOf(11), "FIN0000002", 79, "2.1.2.001.00004"
    ).also { it.trava = travaLocal(); it.conciliacaoDevolucao = conciliacao }

    private val real = mapOf<String, Any?>("Nota" to 286813, "TotalNota" to "0.000000", "TotalDevolucao" to "0.000000",
        "SaqueNota" to "12655.690000", "SaqueDevolvido" to "12655.690000", "Reclassificacoes" to 0)

    private fun processar(total: String = "0", linhas: List<Map<String, Any?>> = listOf(real)) {
        val devolucao = Invoice("C1", null, listOf(Product("PAC0000099", "3", "0").also {
            it.BaseType = 13; it.BaseEntry = 286813; it.BaseLine = 0
        }), "11").also { it.docEntry = 374500; it.docNum = "3231"; it.U_venda_futura = 745; it.DocTotal = total }
        val pagina = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(devolucao))))
        whenever(creditNotes.get(any<Filter>())).doReturn(pagina)
        whenever(creditNotes.getAllNextBy(any(), eq(Invoice::class.java))).doAnswer { pagina.tryGetValues(Invoice::class.java) }
        whenever(estorno.baseInvoiceEntriesFromDevolucao(any())).doReturn(listOf(286813, 286813))
        whenever(conciliacao.reclassificacaoComLegado(any())).thenThrow(IllegalStateException("não tem reclassificação (VFET) ativa"))
        whenever(odbc.consultar(any(), any(), any())).doReturn(QueryResponse(rows = linhas))
        schedule.estorno()
    }

    private fun continuaPendente() {
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test fun `saque direto devolvido so tira a marca da devolucao`() {
        processar()
        verify(estorno, never()).estornar(any(), any(), any())
        verify(invoices, never()).update(any<String>(), any<String>())
        verify(creditNotes).update(eq("{ \"U_conciliar_automatico\" : \"0\"}"), eq("374500"))
    }

    /**
     * O job termina sem marcar a nota (U_vf_estornada): o saldo tem que reconhecer a devolucao pela nota de origem dela, senao
     * a quantidade segue como entregue e toda retirada dela e recusada, sem pendencia nem erro que mostre isso.
     */
    @Test fun `nota de saque direto que o job nao marca conta como devolvida no saldo do contrato`() {
        processar()
        verify(invoices, never()).update(any<String>(), any<String>())
        listOf("saldo-itens-contrato", "contratos-com-saldo").forEach { nome ->
            val sql = Files.readString(Path.of("src/main/resources/odbc/$nome.sql")).lines()
                .filterNot { it.trimStart().startsWith("--") }.joinToString(" ").replace(Regex("\\s+"), " ")
            assertTrue("CASE WHEN n.\"U_vf_estornada\" = 1 OR EXISTS ( SELECT 1 FROM \"RIN1\" b" in sql, nome)
            assertTrue("b.\"BaseType\" = 13 AND b.\"BaseEntry\" = n.\"DocEntry\"" in sql, nome)
            assertFalse("DpmAmnt" in sql || "INV9" in sql, "$nome nao pode deixar de fora a nota que sacou o adiantamento")
        }
    }

    @Test fun `devolucao com valor nem consulta o saque e segue exigindo a reclassificacao`() {
        processar(total = "100.00")
        verifyNoInteractions(odbc)
        continuaPendente()
    }

    @Test fun `sem saque devolvido continua pendente`() { processar(linhas = listOf(real + ("SaqueDevolvido" to "0"))); continuaPendente() }
    @Test fun `nota que nao sacou continua pendente`() { processar(linhas = listOf(real + ("SaqueNota" to "0"))); continuaPendente() }
    @Test fun `nota com saldo continua pendente`() { processar(linhas = listOf(real + ("TotalNota" to "0.01"))); continuaPendente() }
    @Test fun `nota com reclassificacao ativa continua pendente`() { processar(linhas = listOf(real + ("Reclassificacoes" to 1))); continuaPendente() }
    @Test fun `nota de origem que a consulta nao trouxe continua pendente`() { processar(linhas = listOf()); continuaPendente() }
}

class SaqueAdiantamentoSqlTest {
    private fun ler(nome: String) = Files.readString(Path.of("src/main/resources/$nome"))

    @Test fun `saldo sacado do adiantamento vem do SAP, que ja desconta as devolucoes`() {
        listOf("views/adiantamento-apropriado.sql", "odbc/adiantamentos-contrato-classificacao.sql",
            "odbc/vinculo-adiantamentos-candidatos.sql").forEach { nome ->
            val sql = ler(nome).lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
            assertTrue("\"DpmAppl\"" in sql, nome)
            assertFalse("INV9" in sql || "DrawnSum" in sql, "$nome nao pode somar so o saque das notas")
        }
    }

    @Test fun `view do saldo sacado nao tem comentario e mantem parametro e coluna`() {
        val sql = ler("views/adiantamento-apropriado.sql")
        assertFalse("--" in sql || "/*" in sql)
        assertTrue(":docEntry" in sql && "AS soma" in sql)
    }

    @Test fun `saque direto compara nota, devolucao e reclassificacao`() {
        val sql = ler("odbc/devolucao-saque-direto.sql")
        listOf("FROM INV9", "FROM RIN9", "IN ('VFET', 'VFEC')", "\"StornoToTr\"", "\"BPLId\"", ":devolucao").forEach { assertTrue(it in sql, it) }
    }
}
