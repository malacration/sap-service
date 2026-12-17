package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.self.vendafutura.CampoNovoVendaFutura
import br.andrew.sap.model.self.vendafutura.CamposNovosVendaFutura
import br.andrew.sap.services.abstracts.SqlQueriesService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import java.nio.file.Files
import java.nio.file.Path

class InadimplenciaRetiradaVendaFuturaTest {

    private val sqlQueriesService = mock<SqlQueriesService>()
    private val service = ContratoVendaFuturaService(mock(), mock(), sqlQueriesService, mock(), mock())

    @Test
    fun `considera inadimplente quando existe titulo vencido do contrato`() {
        doReturn(odataComTitulo()).`when`(sqlQueriesService)
            .execute(any<String>(), any<List<Parameter>>())

        assertTrue(service.temTituloVencidoNoContrato("CLI001", 42))

        val nome = argumentCaptor<String>()
        val parametros = argumentCaptor<List<Parameter>>()
        verify(sqlQueriesService).execute(nome.capture(), parametros.capture())
        assertTrue(nome.firstValue == "cliente-em-atraso-venda-futura-v2.sql")
        assertTrue(parametros.firstValue.any { it.toString() == "cardCode='CLI001'" })
        assertTrue(parametros.firstValue.any { it.toString() == "idContrato=42" })
    }

    @Test
    fun `v1 so quando a sonda viu a coluna ausente no banco - pendente ou com falha usa a v2`() {
        doReturn(OData(linkedMapOf("value" to "[]"))).`when`(sqlQueriesService)
            .execute(any<String>(), any<List<Parameter>>())
        try {
            CamposNovosVendaFutura.exigirConfirmacao()
            service.temTituloVencidoNoContrato("CLI001", 42) // sonda ainda nao respondeu
            CamposNovosVendaFutura.registrarNoBanco(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL, existe = false)
            service.temTituloVencidoNoContrato("CLI001", 42) // coluna ausente: nao ha original gravado
            CamposNovosVendaFutura.registrarNoBanco(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL, existe = true)
            service.temTituloVencidoNoContrato("CLI001", 42) // coluna existe, Service Layer ainda nao confirmou
        } finally {
            CamposNovosVendaFutura.reiniciar()
        }
        val nome = argumentCaptor<String>()
        verify(sqlQueriesService, org.mockito.kotlin.times(3)).execute(nome.capture(), any<List<Parameter>>())
        assertEquals(listOf("cliente-em-atraso-venda-futura-v2.sql", "cliente-em-atraso-venda-futura.sql",
            "cliente-em-atraso-venda-futura-v2.sql"), nome.allValues)
    }

    @Test
    fun `divida renegociada com a sonda pendente - falha da v2 bloqueia, nunca cai na v1`() {
        doThrow(RuntimeException("invalid column name U_vencimento_original")).`when`(sqlQueriesService)
            .execute(any<String>(), any<List<Parameter>>())
        try {
            CamposNovosVendaFutura.exigirConfirmacao()
            assertThrows<RuntimeException> { service.temTituloVencidoNoContrato("CLI001", 42) }
        } finally {
            CamposNovosVendaFutura.reiniciar()
        }
        verify(sqlQueriesService, org.mockito.kotlin.times(1)).execute(any<String>(), any<List<Parameter>>())
    }

    @Test
    fun `permite retirada quando contrato nao tem titulo vencido`() {
        doReturn(OData(linkedMapOf("value" to "[]"))).`when`(sqlQueriesService)
            .execute(any<String>(), any<List<Parameter>>())

        assertFalse(service.temTituloVencidoNoContrato("CLI001", 42))
    }

    @Test
    fun `nao consulta nem bloqueia quando funcionalidade esta desativada`() {
        val consulta = mock<SqlQueriesService>()
        val desativado = ContratoVendaFuturaService(mock(), mock(), consulta, mock(), mock(), false)

        assertFalse(desativado.temTituloVencidoNoContrato("CLI001", 42))
        verifyNoInteractions(consulta)
    }

    @Test
    fun `sql restringe o titulo ao adiantamento do contrato atual`() {
        val sql = Files.readString(
            Path.of("src/main/resources/views/cliente-em-atraso-venda-futura.sql")
        )

        assertTrue(sql.contains("ODPI dp"))
        assertTrue(sql.contains("INNER JOIN DPI6 p"))
        assertTrue(sql.contains("dp.\"U_venda_futura\" = :idContrato"))
        assertTrue(sql.contains("dp.\"CANCELED\" = 'N'"))
        assertTrue(sql.contains("dp.\"CardCode\" = :cardCode"))
        assertTrue(sql.contains("p.\"Status\" = 'O'"))
        assertTrue(sql.contains("p.\"DueDate\" <= :dataLimite"))
        assertFalse(sql.contains("--"))
        assertFalse(sql.contains("/*"))
    }

    /** A v2 tem os mesmos parametros da v1 e troca o vencimento da parcela pelo original, quando houver. */
    @Test
    fun `v2 usa o vencimento original do boleto reemitido pela troca`() {
        val v1 = Files.readString(Path.of("src/main/resources/views/cliente-em-atraso-venda-futura.sql"))
        val v2 = Files.readString(Path.of("src/main/resources/views/cliente-em-atraso-venda-futura-v2.sql"))
        val parametros = Regex(":[a-zA-Z]+")
        assertTrue(parametros.findAll(v1).map { it.value }.toSet() == parametros.findAll(v2).map { it.value }.toSet())
        assertTrue(v2.contains("IFNULL(dp.\"U_vencimento_original\", p.\"DueDate\") <= :dataLimite"))
        assertTrue(v2.contains("dp.\"U_venda_futura\" = :idContrato"))
        assertFalse(v2.contains("--"))
        assertFalse(v2.contains("/*"))
    }

    private fun odataComTitulo() = OData(linkedMapOf(
        "value" to """[{"TransId":123,"ShortName":"CLI001","DueDate":"20260901"}]"""
    ))
}
