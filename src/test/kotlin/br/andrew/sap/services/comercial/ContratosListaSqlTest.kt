package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.SqlResource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Quem ve o que, valores, filtros e paginas sao testados rodando o SQL: src/test/python/test_contratos_lista_sql.py. */
class ContratosListaSqlTest {
    private val visiveis = SqlResource.carregar("odbc/trecho/contratos-visiveis.sql").replace("{j}", "c")

    @Test
    fun `toda consulta da lista parte da mesma regra de acesso`() {
        assertTrue("(:todos = 1 OR c.\"U_vendedor\" = :vendedor OR c.\"U_filial\" IN (:filiais))" in visiveis)
        listOf("contratos-lista", "contratos-lista-ids", "contratos-lista-vendedores").forEach {
            val sql = SqlResource.carregar("odbc/$it.sql")
            assertTrue(visiveis in sql, it)
            assertFalse("{{" in sql || "--" in sql || "/*" in sql, it)
        }
    }

    /** A view e global no SAP e a API em producao ainda chama a v1. */
    @Test
    fun `v1 continua com os parametros da API antiga`() {
        val v1 = Files.readString(Path.of("src/main/resources/views/contrato-vf/contratos-vendafutura.sql"))
        assertEquals(setOf(":vendedor", ":superVendedor", ":idContrato", ":idContratoIsFilter", ":filial", ":filialIsFilter",
            ":cliente", ":clienteIsFilter", ":status"), Regex(":\\w+").findAll(v1).map { it.value }.toSet())
    }
}
