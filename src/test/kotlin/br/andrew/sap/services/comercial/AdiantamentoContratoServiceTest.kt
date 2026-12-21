package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

class AdiantamentoContratoServiceTest {
    private fun snapshot(cancelado: String = "N", devolvido: Int = 0, pago: String = "0",
                         apropriado: String = "0") = AdiantamentoContrato(
        1, 2, "2027-01-01", BigDecimal("100.00"), cancelado, "O",
        BigDecimal(pago), BigDecimal(apropriado), devolvido)

    @Test
    fun `classifica e calcula o valor considerado`() {
        val cases = listOf(
            snapshot(cancelado = "Y", devolvido = 1, pago = "20") to (ClasseAdiantamento.CANCELADO to "0"),
            snapshot(devolvido = 1) to (ClasseAdiantamento.DEVOLVIDO to "0"),
            snapshot(devolvido = 1, pago = "20") to (ClasseAdiantamento.DEVOLVIDO to "20"),
            snapshot(devolvido = 1, pago = "100") to (ClasseAdiantamento.DEVOLVIDO to "100"),
            snapshot(apropriado = "1") to (ClasseAdiantamento.APROPRIADO to "100.00"),
            snapshot(pago = "99.99") to (ClasseAdiantamento.PAGO to "100.00"),
            snapshot(pago = "20") to (ClasseAdiantamento.PARCIAL to "100.00"),
            snapshot() to (ClasseAdiantamento.ABERTO to "100.00"),
        )
        cases.forEach { (row, expected) ->
            assertEquals(expected.first, row.classe())
            assertEquals(0, row.valorConsiderado().compareTo(BigDecimal(expected.second)))
        }
    }

    @Test
    fun `le a projecao da consulta do service layer`() {
        val page = OData(linkedMapOf("value" to """[{"DocEntry":1,"DocNum":2,"DocDueDate":"2027-01-01","DocTotal":100.00,"Cancelado":"N","DocStatus":"O","Pago":20.00,"Apropriado":0,"Devolvido":0}]"""))
        assertEquals(ClasseAdiantamento.PARCIAL, page.tryGetValues<AdiantamentoContrato>().single().classe())
    }

    @Test
    fun `le a linha do sap-odbc`() {
        val odbc = mock<OdbcClient> {
            on { consultar(any(), eq(mapOf("idContrato" to 7)), any()) } doReturn
                QueryResponse(rows = listOf(mapOf("DocEntry" to 1, "DocNum" to 2, "DocDueDate" to "2027-01-01T00:00",
                    "DocTotal" to "100.00", "Cancelado" to "N", "DocStatus" to "O", "Pago" to "20.00", "Apropriado" to "0", "Devolvido" to 0,
                    "PagamentosInvalidos" to 0, "ApropriacoesInvalidas" to 0)))
        }
        val adiantamento = AdiantamentoContratoService(odbc).classificar(7).single()
        assertEquals(ClasseAdiantamento.PARCIAL, adiantamento.classe())
        assertEquals(java.time.LocalDate.of(2027, 1, 1), adiantamento.vencimento())
    }

    @Test
    fun `consulta soma apenas recebimentos ativos de adiantamentos`() {
        val sql = requireNotNull(javaClass.getResource("/odbc/adiantamentos-contrato-classificacao.sql")).readText()
        assertTrue(sql.contains("SUM(L.\"SumApplied\")"))
        assertTrue(sql.contains("P.\"Canceled\" = 'N'"))
        assertTrue(sql.contains("L.\"InvType\" = '203'"))
        assertTrue(sql.contains("P.\"DocEntry\" = L.\"DocNum\""))
        assertTrue(sql.contains("P.\"DocEntry\" = D.\"DocEntry\""))
    }

    @Test
    fun `pagamento ativo sem valor nao permite calcular saldo`() {
        assertThrows<IllegalArgumentException> { snapshot().copy(PagamentosInvalidos = 1) }
        assertThrows<IllegalArgumentException> { snapshot().copy(ApropriacoesInvalidas = 1) }
    }
}
