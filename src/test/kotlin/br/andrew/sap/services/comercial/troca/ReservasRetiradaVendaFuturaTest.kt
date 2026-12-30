package br.andrew.sap.services.comercial.troca

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Quotation
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.OdbcException
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class ReservasRetiradaVendaFuturaTest {
    private val cotacoes = mock<QuotationsService>()
    private val odbc = mock<OdbcClient>()
    private val reservas = ReservasRetiradaVendaFutura(cotacoes, odbc)

    @Test fun `cotacao aberta bloqueia`() {
        whenever(cotacoes.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf(mock()))
        assertTrue(reservas.existem(658))
    }

    @Test fun `autorizacao pendente bloqueia o contrato do payload`() {
        val cotacao = Quotation("C1", null, listOf(), "2").also { it.U_venda_futura = 658 }
        pendentes(OData().mapper.writeValueAsString(cotacao))
        assertTrue(reservas.existem(658))
        assertFalse(reservas.existem(659))
    }

    private fun pendentes(vararg payloads: String?) {
        whenever(odbc.consultar(argThat { contains("@AUTORIZACAO") && contains("'PENDENTE'") }, any(), any()))
            .thenReturn(QueryResponse(rows = payloads.mapIndexed { i, p -> mapOf("Code" to "${i + 1}", "Payload" to p) }))
    }

    @Test fun `sem autorizacao pendente nao ha reserva, e a falha da leitura nao vira zero`() {
        pendentes()
        assertEquals(emptyMap<String, BigDecimal>(), reservas.emAutorizacao(658))
        assertFalse(reservas.existem(658))
        whenever(odbc.consultar(any(), any(), any())).thenThrow(OdbcException("erro_odbc", "fora do ar"))
        assertThrows<OdbcException> { reservas.emAutorizacao(658) }
        assertThrows<OdbcException> { reservas.existem(658) }
    }

    @Test fun `payload malformado de outro contrato nao atrapalha este`() {
        pendentes("""{"U_venda_futura":659,"DocumentLines":[{"ItemCode":""", """{"U_venda_futura" : "6580","Comments":"cort""",
            """{"U_venda_futura":658,"DocumentLines":[{"ItemCode":"A","Quantity":"4"}]}""")
        assertEquals(mapOf("A" to BigDecimal("4")), reservas.emAutorizacao(658))
        assertTrue(reservas.existem(658))
        assertEquals(emptyMap<String, BigDecimal>(), reservas.emAutorizacao(700))
        assertFalse(reservas.existem(700))
    }

    @Test fun `payload malformado deste contrato, ou que nao diz de qual, falha fechado`() {
        // cortado no meio do numero (65 pode ser 658) e o texto escapado de um comentario tambem nao dizem o contrato
        listOf("""{"U_venda_futura":658,"DocumentLines":[""", "{", "", null, "[]", """{"U_venda_futura":65""",
            """{"Comments":"\"U_venda_futura\":659,""").forEach {
            pendentes(it)
            assertTrue("autorização pendente 1" in assertThrows<IllegalStateException>("$it") { reservas.emAutorizacao(658) }.message!!, "$it")
            assertThrows<IllegalStateException>("$it") { reservas.existem(658) }
        }
    }
}
