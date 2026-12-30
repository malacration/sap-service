package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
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
import org.mockito.kotlin.times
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
    fun `sempre a v2 - se ela falhar (ex - coluna U_vencimento_original ausente) a retirada fica bloqueada`() {
        doThrow(RuntimeException("invalid column name U_vencimento_original")).`when`(sqlQueriesService)
            .execute(any<String>(), any<List<Parameter>>())

        assertThrows<RuntimeException> { service.temTituloVencidoNoContrato("CLI001", 42) }

        val nome = argumentCaptor<String>()
        verify(sqlQueriesService, times(1)).execute(nome.capture(), any<List<Parameter>>())
        assertEquals(listOf("cliente-em-atraso-venda-futura-v2.sql"), nome.allValues, "nunca cai na v1")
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
        val where = v2.substringAfter("WHERE").replace(Regex("\\s+"), " ")
        assertTrue(where.contains("(dp.\"U_vencimento_original\" IS NOT NULL AND dp.\"U_vencimento_original\" <= :dataLimite) " +
            "OR (dp.\"U_vencimento_original\" IS NULL AND p.\"DueDate\" <= :dataLimite)"), where)
        assertTrue(Regex("AND \\( \\(dp.+:dataLimite\\) \\)").containsMatchIn(where), "o OR precisa ficar entre parenteses")
        assertTrue(v2.contains("dp.\"U_venda_futura\" = :idContrato"))
        assertFalse(v2.contains("--"))
        assertFalse(v2.contains("/*"))
    }

    private fun odataComTitulo() = OData(linkedMapOf(
        "value" to """[{"TransId":123,"ShortName":"CLI001","DueDate":"20260901"}]"""
    ))
}

/** O Service Layer recusa (400) parametro comparado com funcao; a view nao sobe e a tela so descobre no uso (404). */
class ViewsParametroSqlTest {
    @Test
    fun `nenhuma view compara parametro com o resultado de uma funcao`() {
        val funcaoComparada = Regex("""\)\s*(<=|>=|<>|=|<|>)\s*:\w+""")
        val views = Files.walk(Path.of("src/main/resources/views")).use { p -> p.filter { it.toString().endsWith(".sql") }.toList() }
        assertTrue(views.size > 90)
        assertEquals(emptyList<String>(), views.filter { funcaoComparada.containsMatchIn(Files.readString(it)) }.map { it.fileName.toString() })
    }
}
