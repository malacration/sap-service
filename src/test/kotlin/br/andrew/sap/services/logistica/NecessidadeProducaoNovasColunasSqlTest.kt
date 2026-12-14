package br.andrew.sap.services.logistica

import br.andrew.sap.services.odbc.SqlResource
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Regras das colunas Em producao e Em carregamento, lidas no texto dos SQLs (nao ha HANA nos testes).
 * Sem comentario aqui dentro do .sql de view nao se aplica: odbc/ pode ter comentario.
 */
class NecessidadeProducaoNovasColunasSqlTest {
    private val principal = SqlResource.carregar("odbc/necessidade-producao.sql")
    private val emProducao = SqlResource.carregar("odbc/necessidade-producao-em-producao.sql")
    private val emCarregamentoPedido = SqlResource.carregar("odbc/necessidade-producao-em-carregamento-pedido.sql")
    private val emCarregamentoNota = SqlResource.carregar("odbc/necessidade-producao-em-carregamento-nota.sql")
    private val emCarregamento = emCarregamentoPedido + "\n" + emCarregamentoNota

    @Test
    fun `em producao so conta ordem planejada ou liberada, de producao ou especial, no deposito escolhido`() {
        for (sql in listOf(principal, emProducao)) {
            assertTrue(sql.contains("ordem.\"Status\" IN ('P', 'R')"))
            assertTrue(sql.contains("ordem.\"Type\" IN ('S', 'P')"))
            assertTrue(sql.contains("ordem.\"Warehouse\" IN (:depositos)"))
            assertTrue(sql.contains("GREATEST(ordem.\"PlannedQty\" - ordem.\"CmpltQty\" - ordem.\"RjctQty\", 0)"))
        }
    }

    @Test
    fun `em carregamento so olha ordem Aberta e fica na unidade de estoque`() {
        for (sql in listOf(principal, emCarregamento)) {
            assertTrue(sql.contains("ordem.\"U_Status\" = 'Aberto'"))
            assertTrue(sql.contains("retirada.\"U_qtdRetirada\" * linha.\"NumPerMsr\""))
            assertTrue(sql.contains("LEAST("))
            assertTrue(sql.contains("linha.\"OpenInvQty\""))
        }
        assertFalse(principal.contains("\"OpenQty\""))
        assertFalse(emCarregamento.contains("\"OpenQty\""))
    }

    @Test
    fun `em carregamento repete os filtros de pedido e de simples faturamento, entao e subconjunto`() {
        val parteDoPedido = principal.substringAfter("EM_CARREG_PEDIDO AS (").substringBefore("RETIRADA_NOTA AS (")
        assertTrue(parteDoPedido.contains("IFNULL(linha.\"Usage\", -1) NOT IN (:utilizacoes)"))
        assertTrue(parteDoPedido.contains("pedido.\"BPLId\" IN (:filiais)"))
        assertTrue(parteDoPedido.contains("linha.\"LineStatus\" = 'O'"))
        val parteDaNota = principal.substringAfter("RETIRADA_NOTA AS (").substringBefore("ALOCADO_NOTA AS (")
        assertTrue(parteDaNota.contains("linha.\"Usage\" IN (:utilizacoes)"))
        assertTrue(parteDaNota.contains("nota.\"BPLId\" IN (:filiais)"))
        assertTrue(parteDaNota.contains("retirada.\"U_baseType\" = 13"))
    }

    @Test
    fun `retirada acumulada na mesma linha nunca passa do que falta entregar`() {
        for (sql in listOf(principal, emCarregamento)) {
            assertTrue(sql.contains("OVER (PARTITION BY \"DocEntry\", \"LineNum\" ORDER BY \"Ordem\")"))
        }
    }

    @Test
    fun `select final devolve as duas colunas e a de carregamento soma pedido e nota`() {
        assertTrue(principal.contains("AS \"EmProducao\""))
        assertTrue(principal.contains("IFNULL(carreg_pedido.\"Qtd\", 0) + IFNULL(carreg_nota.\"Qtd\", 0) AS \"EmCarregamento\""))
    }

    @Test
    fun `detalhe de carregamento traz a ordem e o de producao uma linha por ordem`() {
        assertTrue(emCarregamento.contains("AS \"OrdemCarregamento\""))
        assertTrue(emProducao.contains("AS \"Saldo\""))
        assertFalse(emProducao.contains("GROUP BY"))
    }

    @Test
    fun `linha de nota do detalhe e aditiva - quantidade e saldo sao o alocado a ordem e entregue zero`() {
        val parteDaNota = emCarregamentoNota.substringAfter("'SIMPLES_FATURAMENTO'")
        assertTrue(parteDaNota.contains("SUM(alocado.\"Qtd\")                                   AS \"Quantidade\""))
        assertTrue(parteDaNota.contains("0                                                    AS \"Entregue\""))
        assertTrue(parteDaNota.contains("SUM(alocado.\"Qtd\")                                   AS \"Saldo\""))
        assertFalse(emCarregamento.contains("\"Total\""))
    }
}
