package br.andrew.sap.infrastructure.configurations

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Duration

class CaminhoServiceLayerTest {
    @Test fun `as chaves dos registros nao vao para o log`() {
        mapOf(
            "/b1s/v1/Orders" to "/b1s/v1/Orders",
            "/b1s/v1/Orders(123)/Close" to "/b1s/v1/Orders(…)/Close",
            "/b1s/v1/BusinessPartners('C0001')" to "/b1s/v1/BusinessPartners(…)",
            "/b1s/v1/BusinessPartners('D''AVILA (MATRIZ)/2')/X" to "/b1s/v1/BusinessPartners(…)/X",
            "/b1s/v1/UserFieldsMD(TableName='X',FieldID=1)" to "/b1s/v1/UserFieldsMD(…)",
            "/b1s/v1/A('1')/B('2')" to "/b1s/v1/A(…)/B(…)",
            "/b1s/v1/Items('SEM FIM" to "/b1s/v1/Items(…)",
            "/b1s/v1/Items((12)34)" to "/b1s/v1/Items(…)",
        ).forEach { (caminho, esperado) -> assertEquals(esperado, CaminhoServiceLayer.mascarar(caminho)) }
        assertEquals("", CaminhoServiceLayer.mascarar(null))
    }

    @Test fun `o nome da consulta fica, a menos que carregue um valor`() {
        assertEquals("/b1s/v1/SQLQueries('produto-tabela-v3.sql')/List", CaminhoServiceLayer.mascarar("/b1s/v1/SQLQueries('produto-tabela-v3.sql')/List"))
        assertEquals("/b1s/v1/SQLQueries(…)/List", CaminhoServiceLayer.mascarar("/b1s/v1/SQLQueries('saldo-12345.sql')/List"))
        assertEquals("/b1s/v1/SQLQueries(…)", CaminhoServiceLayer.mascarar("/b1s/v1/SQLQueries('CLIENTE X')"))
        assertEquals("/b1s/v1/Items(…)", CaminhoServiceLayer.mascarar("/b1s/v1/Items('SQLQueries('segredo')')"))
    }

    @Test fun `no meio de um texto so o endereco do Service Layer muda`() {
        mapOf(
            "sem endereco (1) 'a'" to "sem endereco (1) 'a'",
            "400 on GET request for \"https://sap:50000/b1s/v1/BusinessPartners('C 01')/X\": \"{(1)}\"" to "400 on GET request for \"https://sap:50000/b1s/v1/BusinessPartners(…)/X\": \"{(1)}\"",
            "em /b1s/v1/A('D''AVILA (M)') e /b1s/v1/B(2)?x=(3) (4)" to "em /b1s/v1/A(…) e /b1s/v1/B(…)?x=(3) (4)",
            "https://sap/b1s/v1/BusinessPartners(%27C01%27)" to "https://sap/b1s/v1/BusinessPartners(…)",
            "caminho /b1s/v1/Items('SEM FIM\" depois (5)" to "caminho /b1s/v1/Items(…)\" depois (5)",
            "/b1s/v1/Orders(…) limite 1 ms (nada foi enviado)" to "/b1s/v1/Orders(…) limite 1 ms (nada foi enviado)",
            "'/b1s/v1/Orders' e 'outro (6)'" to "'/b1s/v1/Orders' e 'outro (6)'",
            "https://outro.com/x('7')" to "https://outro.com/x('7')",
        ).forEach { (texto, esperado) -> assertEquals(esperado, CaminhoServiceLayer.mascararTexto(texto)) }
    }

    @Test fun `texto longo ou com aspas sem par nao trava o log`() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            listOf("'".repeat(50_001), "('".repeat(50_000), "(".repeat(50_000), "a(1)".repeat(50_000), "(" + "'a'b".repeat(50_000), "('a' ".repeat(20_000))
                .forEach { CaminhoServiceLayer.mascararTexto("/b1s/v1/X(" + it); CaminhoServiceLayer.mascararTexto("/b1s/v1/X" + it) }
        }
    }

    @Test fun `todas as consultas do sistema aparecem pelo nome`() {
        val nomes = File("src/main/resources/views").walk().filter { it.extension == "sql" }.map { it.name }.toList()
        assertTrue(nomes.size > 50)
        nomes.forEach { assertEquals("/b1s/v1/SQLQueries('$it')/List", CaminhoServiceLayer.mascarar("/b1s/v1/SQLQueries('$it')/List")) }
    }
}
