package br.andrew.sap.services.comercial

import br.andrew.sap.model.bankplus.Boleto
import br.andrew.sap.model.bankplus.Empresa
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.OdbcException
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class StatusBoletoAdiantamentoServiceTest {
    private val odbc = mock<OdbcClient>()
    private val bankplus = mock<BankPlusService>()
    private val service = StatusBoletoAdiantamentoService(odbc, bankplus)

    private fun sql(vararg linhas: Map<String, Any?>) =
        whenever(odbc.consultar(any(), eq(mapOf("docEntries" to listOf(123))), eq(1000))).thenReturn(QueryResponse(rows = linhas.toList()))

    private fun empresaDaFilial() = whenever(bankplus.getEmpresas(true)).thenReturn(listOf(Empresa().also { it.codigoDaFilial = "2" }))

    @Test
    fun `retorna todas as situacoes incluindo status desconhecido sem consultar a REST`() {
        sql(mapOf("DocEntry" to 123, "NossoNumero" to "12", "Status" to "Cancelado"), mapOf("DocEntry" to 123, "Status" to null))
        assertEquals(listOf(StatusBoletoAdiantamento("12", "Cancelado"), StatusBoletoAdiantamento(null, null)), service.consultar(123, 2))
        verify(bankplus, never()).getBoletosBy(any(), any(), any(), any())
    }

    @Test
    fun `consulta le o nosso numero com o nome que o servico espera`() {
        val texto = requireNotNull(javaClass.getResource("/odbc/adiantamento-bankplus-status.sql")).readText()
        assertTrue(texto.contains("B.\"OurNumber\" AS \"NossoNumero\""))
    }

    @Test
    fun `indisponibilidade do SQL nao e tratada como lista vazia`() {
        whenever(odbc.consultar(any(), eq(mapOf("docEntries" to listOf(123))), eq(1000))).thenThrow(OdbcException("erro", "Falha"))
        assertThrows<OdbcException> { service.consultar(123, 2) }
    }

    @Test
    fun `sem linha no SQL confirma pela REST do BankPlus`() {
        sql()
        empresaDaFilial()
        whenever(bankplus.getBoletosBy("2", "123", OrigemBoletoEnum.adiantamento, true))
            .thenReturn(listOf(Boleto().also { it.nossoNumero = "99"; it.statusDescricao = "Confirmado" }))
        assertEquals(listOf(StatusBoletoAdiantamento("99", "Confirmado")), service.consultar(123, 2))
    }

    @Test
    fun `sem linha no SQL e REST vazia significa sem boleto`() {
        sql()
        empresaDaFilial()
        whenever(bankplus.getBoletosBy("2", "123", OrigemBoletoEnum.adiantamento, true)).thenReturn(emptyList())
        assertEquals(emptyList<StatusBoletoAdiantamento>(), service.consultar(123, 2))
    }

    @Test
    fun `sem linha no SQL e REST fora do ar ou sem empresa da filial falha fechado`() {
        sql()
        empresaDaFilial()
        whenever(bankplus.getBoletosBy("2", "123", OrigemBoletoEnum.adiantamento, true)).thenThrow(RuntimeException("timeout"))
        assertThrows<BoletoNaoVerificadoException> { service.consultar(123, 2) }

        whenever(bankplus.getEmpresas(true)).thenReturn(listOf(Empresa().also { it.codigoDaFilial = "9" }))
        assertThrows<BoletoNaoVerificadoException> { service.consultar(123, 2) }
    }

    @Test
    fun `varios adiantamentos em uma leitura, REST so para o que nao tem linha, e a falha de um nao derruba os outros`() {
        whenever(odbc.consultar(any(), eq(mapOf("docEntries" to listOf(1, 2, 3))), eq(1000)))
            .thenReturn(QueryResponse(rows = listOf(mapOf("DocEntry" to "1", "NossoNumero" to "12", "Status" to "Cancelado"))))
        empresaDaFilial()
        whenever(bankplus.getBoletosBy("2", "2", OrigemBoletoEnum.adiantamento, true)).thenReturn(emptyList())
        whenever(bankplus.getBoletosBy("2", "3", OrigemBoletoEnum.adiantamento, true)).thenThrow(RuntimeException("timeout"))

        val lidos = service.consultarVarios(listOf(1, 2, 3), 2)

        assertEquals(listOf(StatusBoletoAdiantamento("12", "Cancelado")), lidos.getValue(1).getOrThrow())
        assertEquals(emptyList<StatusBoletoAdiantamento>(), lidos.getValue(2).getOrThrow())
        assertTrue(lidos.getValue(3).exceptionOrNull() is BoletoNaoVerificadoException)
        verify(odbc).consultar(any(), any(), any())
        verify(bankplus, never()).getBoletosBy("2", "1", OrigemBoletoEnum.adiantamento, true)
    }

    @Test
    fun `sem adiantamento nenhum nao consulta nada`() {
        assertTrue(service.consultarVarios(listOf(), 2).isEmpty())
        verify(odbc, never()).consultar(any(), any(), any())
    }
}
