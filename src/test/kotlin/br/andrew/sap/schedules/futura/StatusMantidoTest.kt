package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.correcao.CatalogoCorrecoes
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate

/** Decisao do usuario de 2026-12-29: 369, 474 e 177 ficam entregues mesmo sem nada entregue; a regra dos outros nao muda. */
class StatusMantidoTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val odbc = mock<OdbcClient>()
    private val trava = TravaContratoVendaFutura(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java), true)
    private val status = StatusContratoVendaFuturaService(contratos, mock<InvoiceService>(), mock<CreditNotesService>(), mock(), odbc)
        .also { it.trava = trava; it.catalogo = CatalogoCorrecoes("SBOGRUPOROVEMA") }

    @Test
    fun `rotina reabre o contrato sem entrega, menos os que o usuario mandou manter`() {
        val candidatos = listOf(177, 369, 474, 585, 900)
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse())
        whenever(odbc.consultar(any(), eq(emptyMap()), eq(1000))).thenReturn(QueryResponse(rows = candidatos.map { mapOf("DocEntry" to it) }))
        candidatos.forEach { id ->
            val contrato = Contrato(1, "C", mutableListOf(Item("A", "Item", 10.0, 10.0, 10.0, 0.0, 0.0, "UN")), 7, "Cliente", 2, 0.0).also { it.DocEntry = id; it.U_status = Status.entregue }
            whenever(contratos.getById(id)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        }
        ConcluiContratosSchedule(mock(), contratos, status, odbc, trava, "ADT", listOf(2), 1, 79, "controle").execute()
        listOf(177, 369, 474).forEach { verify(contratos, never()).update(any<Any>(), eq("$it")) }
        listOf(585, 900).forEach { verify(contratos).update(eq(mapOf("U_status" to Status.aberto)), eq("$it")) }
    }

    @Test
    fun `devolucao pelo portal tambem nao muda a situacao deles`() {
        listOf(177, 369, 474).forEach { org.junit.jupiter.api.Assertions.assertNull(status.reabrirSeEntregaDesfeita(it)) }
        org.mockito.kotlin.verifyNoInteractions(contratos)
    }
}
