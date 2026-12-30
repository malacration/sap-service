package br.andrew.sap.services.odbc

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class SqlResourceTrechoTest {
    @Test
    fun `todas as consultas saem sem marcador e sem comentario`() {
        val pasta = Path.of("src/main/resources/odbc")
        val nomes = Files.list(pasta).use { l -> l.filter { it.toString().endsWith(".sql") }.map { it.fileName.toString() }.toList() }
        assertTrue(nomes.size > 50)
        nomes.forEach { nome ->
            val sql = SqlResource.carregar("odbc/$nome")
            assertFalse(Regex("\\{\\{[a-z-]+:").containsMatchIn(sql) || "{j}" in sql || "--" in sql, nome)
        }
    }

    @Test
    fun `quem le o codigo da reclassificacao usa o que vale, com o alias da consulta`() {
        mapOf("reclassificacao-entrega-ativa" to "lancamento", "reclassificacao-entrega-legado-ativa" to "lancamento",
            "correcao-pendencias-documentos" to "j", "correcao-pendencias-pulados" to "j", "diagnostico-devolucao-entrega-pendente" to "lanc",
            "sanitizacao-contratos-candidatos" to "j", "reclassificacoes-codigo-divergente" to "j").forEach { (nome, alias) ->
            assertTrue("cr_v.\"TransId\" = $alias.\"TransId\"" in SqlResource.carregar("odbc/$nome.sql"), nome)
        }
    }
}
