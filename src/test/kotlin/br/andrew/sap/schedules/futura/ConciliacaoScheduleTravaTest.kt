package br.andrew.sap.schedules.futura

import JournalEntry
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.comercial.IntegridadeContratoVendaFutura
import br.andrew.sap.services.comercial.ListaCorrecaoPendencias
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.ResultadoRedutora
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate

/**
 * A devolucao do portal desfaz a apropriacao e reapropria o saldo sob a trava do contrato. O schedule
 * de apropriacao usa a mesma trava (contrato ocupado fica para a proxima rodada) e reconfere a nota e o
 * VFET dentro dela, porque os leu antes.
 */
class ConciliacaoScheduleTravaTest {

    private val journals = mock<JournalEntriesService>()
    private val invoices = mock<InvoiceService>()
    private val sobra = mock<SobraAdiantamentoVendaFuturaService>()
    private val lista = mock<ListaCorrecaoPendencias>()
    private val trava = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true)
    private val schedule = ConciliacaoVendaFuturaSchedule(journals, invoices, sobra, lista, listOf(11)).also { it.trava = trava; it.conciliacaoDevolucao = mock() }

    private fun nota(estornada: Int) = Invoice("C1", null, listOf(), "11").also {
        it.docEntry = 273730; it.docNum = "75656"; it.U_venda_futura = 627; it.U_vf_estornada = estornada
    }

    private val vfet = JournalEntry(listOf(), "Reclassificação entrega").also { it.JdtNum = 1533472; it.TransactionCode = "VFET" }

    private fun noSap(estornada: Int, codigo: String) {
        val mapper = OData().mapper
        whenever(invoices.getById(273730)).doReturn(OData(linkedMapOf("value" to mapper.writeValueAsString(nota(estornada)))))
        val lancamento = JournalEntry(listOf(), "Reclassificação entrega").also { it.JdtNum = 1533472; it.TransactionCode = codigo }
        whenever(journals.getById(1533472)).doReturn(OData(linkedMapOf("value" to mapper.writeValueAsString(lancamento))))
    }

    @Test
    fun `contrato ocupado fica para a proxima rodada`() {
        noSap(0, "VFET")
        trava.executar(627) { schedule.apropriarNaTrava(nota(0), vfet) }
        verify(sobra, never()).apropriar(any(), any())
    }

    private val apropriacao = mock<ApropriacaoDevolucaoService>()
    private val integridade = mock<IntegridadeContratoVendaFutura>()

    private fun devolvida() {
        noSap(1, "VFET")
        val odbc = mock<br.andrew.sap.services.odbc.OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { c -> br.andrew.sap.services.odbc.QueryResponse(rows =
            if ("UltimaDevolucao" in c.getArgument<String>(0)) listOf(mapOf<String, Any?>("UltimaDevolucao" to 326673)) else listOf()) }
        whenever(apropriacao.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doReturn(ResultadoRedutora())
        whenever(integridade.problemas(any(), any(), any())).doReturn(listOf())
        schedule.odbc = odbc
        schedule.apropriacaoDevolucao = apropriacao
        schedule.integridade = integridade
    }

    private fun nadaLancado() {
        verify(apropriacao, never()).fecharRedutora(any(), any(), any(), any(), any(), any(), any())
        verify(sobra, never()).apropriar(any(), any())
    }

    @Test
    fun `saldo devolvido so e reapropriado se o contrato fica integro`() {
        devolvida()
        whenever(integridade.problemas(org.mockito.kotlin.eq(627), org.mockito.kotlin.eq(273730), any())).doReturn(listOf("NF 1 apropriada 2 vezes"))
        schedule.apropriarNaTrava(nota(1), vfet)
        nadaLancado()
    }

    @Test
    fun `devolucao do portal parada no meio e deixada para ela mesma terminar`() {
        devolvida()
        val odbc = schedule.odbc!!
        whenever(odbc.consultar(argThat { "U_operacao_portal" in this }, org.mockito.kotlin.eq(mapOf("contrato" to 627, "nota" to 273730)), any()))
            .doReturn(br.andrew.sap.services.odbc.QueryResponse(rows = listOf(mapOf<String, Any?>("DocEntry" to 326673))))
        schedule.apropriarNaTrava(nota(1), vfet)
        nadaLancado()
    }

    @Test
    fun `nota da lista de correcao nunca e apropriada pelo schedule`() {
        whenever(lista.contemNota(273730)).doReturn(true)
        devolvida()
        schedule.apropriarNaTrava(nota(1), vfet)
        noSap(0, "VFET")
        schedule.apropriarNaTrava(nota(0), vfet)
        nadaLancado()
    }

    @Test
    fun `contrato da lista de correcao e pulado inteiro, mesmo com nota fora dela`() {
        whenever(lista.contemContrato(627)).doReturn(true)
        devolvida()
        schedule.apropriarNaTrava(nota(1), vfet)
        noSap(0, "VFET")
        schedule.apropriarNaTrava(nota(0), vfet)
        nadaLancado()
    }

    @Test
    fun `falha ao ler a lista nao lanca nada`() {
        devolvida()
        whenever(lista.contemContrato(any())).thenThrow(IllegalStateException("lista ilegivel"))
        listOf(0, 1).forEach { estornada ->
            org.junit.jupiter.api.assertThrows<IllegalStateException> { schedule.apropriarNaTrava(nota(estornada), vfet) }
        }
        nadaLancado()
    }

    @Test
    fun `entrega devolvida reapropria somente o saldo dentro da trava`() {
        devolvida()

        schedule.apropriarNaTrava(nota(0), vfet)

        verify(sobra, never()).apropriar(any(), any())
        verify(apropriacao).fecharRedutora(argThat { docEntry == 273730 && U_vf_estornada == 1 },
            org.mockito.kotlin.eq(1533472), org.mockito.kotlin.eq("SAP-ORIN-326673"), org.mockito.kotlin.eq(emptyList()),
            org.mockito.kotlin.eq("326673"), any(), any())
    }

    @Test
    fun `reclassificacao que virou VFEC nao e apropriada de novo`() {
        noSap(0, "VFEC")
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra, never()).apropriar(any(), any())
    }

    @Test
    fun `contrato livre apropria com a nota relida`() {
        noSap(0, "VFET")
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra).apropriar(argThat { docEntry == 273730 && U_vf_estornada == 0 }, any())
    }

    @Test
    fun `nota cancelada nao e apropriada`() {
        val mapper = OData().mapper
        whenever(invoices.getById(273730)).doReturn(OData(linkedMapOf("value" to mapper.writeValueAsString(
            nota(0).also { it.Cancelled = br.andrew.sap.model.enums.Cancelled.tYES }))))
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra, never()).apropriar(any(), any())
    }

    @Test
    fun `devolucao feita no SAP e ainda nao processada impede a apropriacao`() {
        noSap(0, "VFET")
        val odbc = mock<br.andrew.sap.services.odbc.OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).doReturn(br.andrew.sap.services.odbc.QueryResponse(
            rows = listOf(mapOf<String, Any?>("Linha" to 0, "Devolvido" to 3))))
        schedule.conciliacaoDevolucao = br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService(odbc, mock())
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra, never()).apropriar(any(), any())
    }

    private fun divergentes(vararg linhas: Map<String, Any?>) {
        val odbc = mock<br.andrew.sap.services.odbc.OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { c -> br.andrew.sap.services.odbc.QueryResponse(
            rows = if ("\"Codigo\"" in c.getArgument<String>(0)) linhas.toList() else listOf()) }
        schedule.odbc = odbc
    }

    @Test
    fun `rotina pula o VFET ja apropriado de mes bloqueado e pega o VFEC cuja apropriacao foi desfeita`() {
        fun lancamento(id: Int, codigo: String) = JournalEntry(listOf(), "m").also { it.JdtNum = id; it.TransactionCode = codigo }
        whenever(journals.getAll(org.mockito.kotlin.eq(JournalEntry::class.java), any())).doReturn(listOf(lancamento(1, "VFET"), lancamento(2, "VFET")))
        whenever(journals.getById(3)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(lancamento(3, "VFEC")))))
        divergentes(mapOf("TransId" to 2, "Codigo" to "VFEC", "Aberta" to "N"), mapOf("TransId" to 3, "Codigo" to "VFET", "Aberta" to "S"),
            mapOf("TransId" to 4, "Codigo" to "VFET", "Aberta" to "N"))
        org.junit.jupiter.api.Assertions.assertEquals(listOf(1, 3), schedule.reclassificacoesAbertas().map { it.JdtNum })
        verify(journals, never()).getById(4)
    }

    @Test
    fun `rotulo VFEC so e apropriado quando o codigo que vale e VFET`() {
        noSap(0, "VFEC")
        divergentes()
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra, never()).apropriar(any(), any())
        divergentes(mapOf("TransId" to 1533472, "Codigo" to "VFET", "Aberta" to "S"))
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra).apropriar(any(), any())
    }
}
