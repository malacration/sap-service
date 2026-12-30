package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** VFET lancado antes de 2025-03-24 tem o Memo fixo, sem contrato nem NF: so ele e aceito quando a chave atual nao acha nada. */
class ReclassificacaoLegadoTest {
    private val odbc = mock<OdbcClient>()
    private val service = ConciliacaoDevolucaoEntregaService(odbc, mock())
    private val nota = Invoice("C1", null, listOf(), "2").also { it.docEntry = 10; it.docNum = "3808"; it.U_venda_futura = 627 }
    private fun linha(id: Int, codigo: String = "VFET") = mapOf<String, Any?>("TransId" to id, "TransCode" to codigo)

    private fun sap(atual: List<Map<String, Any?>>, legado: List<Map<String, Any?>>) {
        whenever(odbc.consultar(any(), any(), any())).thenAnswer {
            val params = it.getArgument<Map<String, Any?>>(1)
            QueryResponse(rows = if (params["memo"] == MEMO_RECLASSIFICACAO_LEGADO) legado else atual)
        }
    }

    @Test fun `chave atual tem prioridade`() {
        sap(listOf(linha(1)), listOf(linha(2)))
        assertEquals(1, service.reclassificacaoComLegado(nota).transId)
    }

    @Test fun `sem a chave atual aceita um unico VFET legado`() {
        sap(listOf(), listOf(linha(2)))
        assertEquals(2, service.reclassificacaoComLegado(nota).transId)
    }

    @Test fun `legado repetido entre series para`() {
        sap(listOf(), listOf(linha(2), linha(3)))
        assertThrows<IllegalStateException> { service.reclassificacaoComLegado(nota) }
    }

    @Test fun `nenhum para`() {
        sap(listOf(), listOf())
        assertThrows<IllegalStateException> { service.reclassificacaoComLegado(nota) }
    }

    @Test fun `memo antigo exige uma linha do cliente da nota`() {
        var cliente: Any? = null
        whenever(odbc.consultar(any(), any(), any())).thenAnswer {
            val params = it.getArgument<Map<String, Any?>>(1)
            if (params["memo"] == MEMO_RECLASSIFICACAO_LEGADO) cliente = params["cliente"]
            QueryResponse(rows = if (params["memo"] == MEMO_RECLASSIFICACAO_LEGADO) listOf(linha(2)) else listOf())
        }
        assertEquals(2, service.reclassificacaoComLegado(nota).transId)
        assertEquals("C1", cliente)
        val sql = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/odbc/reclassificacao-entrega-legado-ativa.sql"))
        assert("\"ShortName\" = :cliente" in sql)
    }
}

