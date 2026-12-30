package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal

class ConcluiContratosTravaTest {
    private val odbc = mock<OdbcClient>()
    private val trava = TravaContratoVendaFutura(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java), true)
    private val schedule = ConcluiContratosSchedule(mock(), mock(), mock(), odbc, trava, "ADT", listOf(2), 1, 79, "controle")

    @Test fun `contrato ocupado nao sofre atualizacao`() {
        var executou = false
        trava.executar(1) { schedule.emCadaContrato(1) { executou = true } }
        assertFalse(executou)
    }

    @Test fun `consulta de uma etapa que falha nao impede as outras`() {
        val consultas = mock<SqlQueriesService>()
        whenever(odbc.consultar(any(), any(), any())).thenThrow(IllegalStateException("gateway fora"))
        ConcluiContratosSchedule(consultas, mock(), mock(), odbc, trava, "ADT", listOf(2), 1, 79, "controle").execute()
        verify(odbc).consultar(any(), eq(mapOf("contrato" to 0)), any())
        verify(consultas).execute(eq("entrega-finalizada.sql"), any<List<br.andrew.sap.infrastructure.odata.Parameter>>())
    }

    @Test fun `revisao manual tambem respeita a trava`() {
        val contratos = mock<br.andrew.sap.services.comercial.ContratoVendaFuturaService>()
        val status = br.andrew.sap.services.comercial.StatusContratoVendaFuturaService(contratos, mock(), mock(), mock(), odbc)
            .also { it.trava = trava }
        val resultado = trava.executar(1) { status.aplicar(1) }
        assertEquals("ERRO", resultado.status)
        org.mockito.kotlin.verifyNoInteractions(contratos)
    }

    @Test fun `candidatos vem da mesma consulta e cada um e conferido dentro da trava`() {
        val contratos = mock<br.andrew.sap.services.comercial.ContratoVendaFuturaService>()
        val status = mock<br.andrew.sap.services.comercial.StatusContratoVendaFuturaService>()
        listOf(1, 2, 3).forEach { id ->
            val contrato = br.andrew.sap.model.self.vendafutura.Contrato(1, "C", mutableListOf(), 7, "Cliente", 2, 0.0)
                .also { it.DocEntry = id; it.U_status = br.andrew.sap.model.self.vendafutura.Status.entregue }
            whenever(contratos.getById(id)).thenReturn(br.andrew.sap.infrastructure.odata.OData(linkedMapOf("value" to
                br.andrew.sap.infrastructure.odata.OData().mapper.writeValueAsString(contrato))))
        }
        whenever(status.entregas(any())).thenReturn(emptyList())
        whenever(odbc.consultar(any(), eq(mapOf("contrato" to 0)), any()))
            .thenReturn(QueryResponse(rows = listOf(1, 2, 3).map { mapOf("docEntry" to it, "apropriado" to "0") }))
        listOf(1 to "0.00", 2 to null, 3 to "5.00").forEach { (id, apropriado) ->
            whenever(odbc.consultar(any(), eq(mapOf("contrato" to id)), eq(2)))
                .thenReturn(QueryResponse(rows = listOfNotNull(apropriado?.let { mapOf("apropriado" to it) })))
        }
        ConcluiContratosSchedule(mock(), contratos, status, odbc, trava, "ADT", listOf(2), 1, 79, "controle")
            .atualizarStatusContratosFinanceiramenteConcluidos()
        listOf(1, 2, 3).forEach { org.mockito.kotlin.verify(contratos).getById(it) }
        org.mockito.kotlin.verify(status).atualizar(eq(1), eq(br.andrew.sap.model.self.vendafutura.Status.concluido), any(), any(), org.mockito.kotlin.anyOrNull())
        listOf(2, 3).forEach { org.mockito.kotlin.verify(status, org.mockito.kotlin.never()).atualizar(eq(it), any(), any(), any(), org.mockito.kotlin.anyOrNull()) }
    }

    /** Contratos 250, 477 e 679 (homologacao): a baixa com spread apropriou menos e lancou o resto como perda. */
    @Test fun `perda lancada na baixa com spread completa o apropriado, e so ate o valor dela`() {
        fun concluiu(apropriado: String, perda: String): Boolean {
            val contratos = mock<ContratoVendaFuturaService>()
            val status = mock<br.andrew.sap.services.comercial.StatusContratoVendaFuturaService>()
            val contrato = Contrato(1, "C", mutableListOf(), 7, "Cliente", 2, 100.0).also { it.DocEntry = 1; it.U_status = Status.entregue }
            whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
            whenever(status.entregas(any())).thenReturn(emptyList())
            whenever(odbc.consultar(any(), any(), any()))
                .thenReturn(QueryResponse(rows = listOf(mapOf("docEntry" to 1, "apropriado" to apropriado, "perda" to perda))))
            ConcluiContratosSchedule(mock(), contratos, status, odbc, trava, "ADT", listOf(2), 1, 79, "controle")
                .atualizarStatusContratosFinanceiramenteConcluidos()
            return org.mockito.kotlin.mockingDetails(status).invocations.any { it.method.name == "atualizar" }
        }
        assertTrue(concluiu("99.99", "0.01"))
        assertTrue(concluiu("99.28", "0.72"))
        assertTrue(concluiu("100", "0.04"), "apropriado inteiro conclui como antes")
        assertFalse(concluiu("99.99", "0"), "diferenca sem perda lancada")
        assertFalse(concluiu("99.98", "0.01"), "falta mais que a perda lancada")
        assertFalse(concluiu("100.01", "0.01"), "sobra nunca conclui")
    }

    /** Contratos 318, 353, 656, 693 e 727: toda a entrega sacou o adiantamento na propria nota, sem reclassificacao. */
    @Test fun `contrato entregue so com notas que sacaram o adiantamento direto passa a entregue`() {
        val contrato = Contrato(1, "C", mutableListOf(Item("A", "Produto", 10.0, 750.0, 10.0, 0.0, 0.0, "SC")), 7, "Cliente", 2)
            .also { it.DocEntry = 693; it.U_status = Status.aberto }
        fun rodar(quantidade: String): ContratoVendaFuturaService {
            val contratos = mock<ContratoVendaFuturaService>()
            whenever(contratos.getById(693)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
            val nota = Document("C", "2027-01-16", listOf(Product("A", quantidade, "10")), "2").also {
                it.docEntry = 1; it.docObjectCode = DocumentTypes.oInvoices; it.Cancelled = Cancelled.tNO; it.U_entrega_vf = 1; it.docDate = "2026-12-01"
            }
            val invoices = mock<InvoiceService>()
            whenever(invoices.getAll(eq(Document::class.java), any<Filter>())).thenAnswer {
                if ("U_entrega_vf eq '1'" in it.getArgument<Filter>(1).toString()) listOf(nota) else listOf<Document>()
            }
            val creditNotes = mock<CreditNotesService>()
            whenever(creditNotes.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf())
            val impostos = mock<ImpostosDesonerados>().also { whenever(it.ids).thenReturn(listOf()) }
            whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf()))
            val consultas = mock<SqlQueriesService>()
            whenever(consultas.execute("entrega-finalizada.sql")).thenReturn(OData(linkedMapOf("value" to """[{"DocEntry":693}]""")))
            ConcluiContratosSchedule(consultas, contratos, StatusContratoVendaFuturaService(contratos, invoices, creditNotes, impostos, odbc, "ADT"),
                odbc, trava, "ADT", listOf(2), 1, 79, "controle").execute()
            return contratos
        }
        verify(rodar("750")).update(mapOf("U_status" to Status.entregue), "693")
        verify(rodar("749"), never()).update(any<Any>(), any<String>())
    }

    @Test fun `saldo financeiro e relido pelo contrato e pode deixar de ser candidato`() {
        whenever(odbc.consultar(any(), eq(mapOf("contrato" to 1)), eq(2)))
            .thenReturn(QueryResponse(rows = listOf(mapOf("apropriado" to "99.99"))), QueryResponse(rows = emptyList()))
        assertEquals(SaldoFinanceiro(BigDecimal("99.99"), BigDecimal.ZERO), schedule.saldoFinanceiroAtual(1))
        assertNull(schedule.saldoFinanceiroAtual(1))
    }
}
