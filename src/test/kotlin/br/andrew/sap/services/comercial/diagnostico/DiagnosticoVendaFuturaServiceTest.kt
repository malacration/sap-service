package br.andrew.sap.services.comercial.diagnostico

import br.andrew.sap.services.comercial.diagnostico.CausaDiagnostico.*
import br.andrew.sap.services.comercial.diagnostico.ConsultaDiagnostico.*
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.OdbcException
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.odbc.SqlResource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class DiagnosticoVendaFuturaServiceTest {

    private fun causa(d: DiagnosticoVendaFutura, c: CausaDiagnostico) = d.causas.singleOrNull { it.causa == c }

    @Test
    fun `658 - frete subiu com log, ODPI devolvido vinculado e complementar com vencimento do devolvido`() {
        val d = DiagnosticoVendaFuturaService.montar(658, mapOf(
            Q1 to listOf(mapOf("Contrato" to 658, "PorUnAntes" to "7.2", "PorUnDepois" to "22.4")),
            Q2 to listOf(mapOf("Contrato" to 658, "Diferenca" to "7046.96", "BoletosQueValem" to "23082.24")),
            Q3 to listOf(mapOf("Contrato" to 658, "DocEntry" to 15758, "DocDueDate" to "2026-12-20")),
            Q7 to listOf(mapOf("Contrato" to "658", "DocEntry" to 14428, "DocDueDate" to "20261220")),
        ))
        assertEquals(listOf(658), causa(d, C1)!!.contratos)
        assertEquals(2, causa(d, C1)!!.evidencias.size, "Q1 + ODPI posterior (Q3) do mesmo contrato")
        assertEquals(15758, causa(d, C3)!!.evidencias.single()["DocEntry"])
        assertEquals(listOf(658), causa(d, C4)!!.contratos)
        assertEquals(null, causa(d, C8), "diferenca ja explicada por C1")
    }

    @Test
    fun `frete diferente do pedido sem versao no log e C5, nao C1`() {
        val d = DiagnosticoVendaFuturaService.montar(null, mapOf(
            Q2 to listOf(mapOf("Contrato" to 700, "Diferenca" to "-300", "BoletosQueValem" to "1000")),
            Q5 to listOf(mapOf("Contrato" to 700), mapOf("Contrato" to 701)),
        ))
        assertEquals(listOf(700), causa(d, C5)!!.contratos, "701 nao diverge na Q2")
        assertEquals(null, causa(d, C1))
    }

    @Test
    fun `falta de boleto sem outra explicacao vira candidato a C8, contrato sem boleto nao`() {
        val d = DiagnosticoVendaFuturaService.montar(null, mapOf(
            Q2 to listOf(
                mapOf("Contrato" to 800, "Diferenca" to "500", "BoletosQueValem" to "1500"),
                mapOf("Contrato" to 801, "Diferenca" to "2000", "BoletosQueValem" to "0")),
        ))
        assertEquals(listOf(800), causa(d, C8)!!.contratos)
        assertTrue(d.observacoes.any { it.contains("sem boleto emitido") })
    }

    @Test
    fun `C2, C6 e C7 vem direto das consultas`() {
        val d = DiagnosticoVendaFuturaService.montar(null, mapOf(
            Q6 to listOf(mapOf("Contrato" to 517)), Q8 to listOf(mapOf("Contrato" to 900)), Q9 to listOf(mapOf("Contrato" to 901))))
        assertEquals(listOf(517), causa(d, C2)!!.contratos)
        assertEquals(listOf(900), causa(d, C6)!!.contratos)
        assertEquals(listOf(901), causa(d, C7)!!.contratos)
    }

    @Test
    fun `roda as 9 consultas com o filtro de contrato e nao devolve causa sem evidencia`() {
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).doReturn(QueryResponse())
        val d = DiagnosticoVendaFuturaService(odbc).diagnosticar(517)
        val params = argumentCaptor<Map<String, Any?>>()
        verify(odbc, times(9)).consultar(any(), params.capture(), eq(DiagnosticoVendaFuturaService.LIMITE_LINHAS))
        assertTrue(params.allValues.all { it == mapOf("contrato" to 517) })
        assertTrue(d.causas.isEmpty())
        assertEquals(9, d.consultas.size)
        assertThrows<IllegalArgumentException> { DiagnosticoVendaFuturaService(odbc).diagnosticar(0) }
    }

    @Test
    fun `consultas sao somente leitura, com o filtro de contrato e sem dado pessoal do cliente`() {
        (ConsultaDiagnostico.entries.map { it.name to it.recurso } +
            ("T10" to "odbc/diagnostico-comissao-sem-teto-desconto.sql")).forEach { (nome, recurso) ->
            val q = object { val name = nome }
            val sql = SqlResource.carregar(recurso)
            val upper = sql.uppercase()
            assertTrue(upper.startsWith("SELECT") || upper.startsWith("WITH"), q.name)
            listOf("INSERT ", "UPDATE ", "DELETE ", "MERGE ", "UPSERT ", "CALL ", "/*").forEach {
                assertFalse(upper.contains(it), "${q.name} contem $it")
            }
            if (nome != "T10") assertTrue(sql.contains(":contrato = 0"), "${q.name} sem filtro por contrato")
            assertFalse(sql.contains("\"CardName\"") || sql.contains("\"LicTradNum\""), "${q.name} traz dado do cliente")
            assertFalse(sql.lineSequence().any { it.contains("--") }, "${q.name} enviaria comentario")
        }
    }

    @Test
    fun `consulta que falha vira indisponivel e as outras seguem`() {
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { inv ->
            val sql = inv.getArgument<String>(0)
            when {
                sql == SqlResource.carregar(Q4.recurso) -> throw OdbcException("erro_banco", "invalid column name: C.U_tipoFrete")
                sql == SqlResource.carregar(Q6.recurso) -> QueryResponse(rows = listOf(mapOf("Contrato" to 517)))
                else -> QueryResponse()
            }
        }
        val d = DiagnosticoVendaFuturaService(odbc).diagnosticar(517)
        verify(odbc, times(9)).consultar(any(), any(), any())
        assertEquals(listOf(517), causa(d, C2)!!.contratos, "Q6 rodou apesar da Q4")
        val q4 = d.consultas.single { it.consulta == Q4 }
        assertEquals("invalid column name: C.U_tipoFrete", q4.erro)
        assertTrue(q4.linhas.isEmpty())
        assertTrue(d.consultas.filter { it.consulta != Q4 }.all { it.erro == null })
        assertTrue(d.observacoes.contains("Q4 indisponível: invalid column name: C.U_tipoFrete"), d.observacoes.toString())
        assertTrue(d.causasNaoAvaliadas.isEmpty(), "nenhuma causa depende da Q4")
    }

    @Test
    fun `causa que depende de consulta que falhou nao e avaliada`() {
        val d = DiagnosticoVendaFuturaService.montar(null, mapOf(
            Q2 to listOf(mapOf("Contrato" to 800, "Diferenca" to "500", "BoletosQueValem" to "1500")),
            Q6 to listOf(mapOf("Contrato" to 517))),
            falhas = mapOf(Q1 to "timeout"))
        assertEquals(null, causa(d, C8), "sem Q1 a sobra de C8 seria falso sinal")
        assertEquals(listOf(C1, C5, C8), d.causasNaoAvaliadas)
        assertEquals(listOf(517), causa(d, C2)!!.contratos)
        assertTrue(d.observacoes.any { it == "Q1 indisponível: timeout" })
        assertTrue(d.observacoes.any { it.contains("C1, C5, C8") })
    }

    @Test
    fun `todas as consultas falhando ainda devolve o diagnostico`() {
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).thenThrow(RuntimeException("sap-odbc fora\n  do ar"))
        val d = DiagnosticoVendaFuturaService(odbc).diagnosticar(null)
        assertTrue(d.causas.isEmpty())
        assertEquals(CausaDiagnostico.entries.toList(), d.causasNaoAvaliadas)
        assertTrue(d.consultas.all { it.erro == "sap-odbc fora do ar" })
    }

    @Test
    fun `Q4 nao le U_tipoFrete e compara Incoterms como texto`() {
        val sql = SqlResource.carregar(Q4.recurso)
        assertFalse(sql.contains("U_tipoFrete"))
        assertTrue(sql.contains("TRIM(t.\"Incoterms\") = '9'"))
        assertFalse(Regex("\"Incoterms\"\\)?\\s*(=|<>)\\s*\\d").containsMatchIn(sql), "comparacao numerica com Incoterms")
    }

    @Test
    fun `devolucao parada aparece depois de uma hora, com ou sem a nota marcada`() {
        val sql = SqlResource.carregar("odbc/diagnostico-devolucao-entrega-parada.sql")
        assertFalse(sql.contains("U_vf_estornada"), "a falha para antes de a nota ser marcada")
        assertTrue(sql.contains(":contrato = 0") && !sql.contains("--") && !sql.contains("CardCode"))
        // a devolucao de adiantamento do portal nunca sai da fila; a feita no SAP continua aparecendo
        listOf(sql, SqlResource.carregar("odbc/correcao-pendencias-pulados.sql")).forEach {
            assertTrue(Regex("""NOT \(IFNULL\(\w+\."U_operacao_portal", ''\) <> '' AND EXISTS \(\s*SELECT 1 FROM RIN1 [^)]*"BaseType" = 203\)\)""").containsMatchIn(it))
            assertTrue("\"CANCELED\" = 'N'" in it)
        }
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(eq(sql), eq(mapOf("contrato" to 745)), any())).doReturn(QueryResponse(rows = listOf(
            mapOf("DevolucaoDocNum" to 1, "MinutosParada" to "59"), mapOf("DevolucaoDocNum" to 2, "MinutosParada" to "60"),
            mapOf("DevolucaoDocNum" to 3, "MinutosParada" to 17000))))
        assertEquals(listOf(2, 3), DiagnosticoVendaFuturaService(odbc).devolucoesParadas(745).map { it["DevolucaoDocNum"] })
    }
}
