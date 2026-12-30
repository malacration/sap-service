package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class CandidatosVinculoAdiantamentoServiceTest {
    private fun linha(): Map<String, Any?> = mapOf(
        "DocEntry" to 2, "DocNum" to 22, "DocDate" to "2026-12-16", "CardCode" to "C1", "BPLId" to 1,
        "DocTotal" to "100.00", "PaidToDate" to "100.00", "CANCELED" to "N", "DocStatus" to "C",
        "CtlAccount" to "1.1.2.001.00001", "ContaCliente" to "1.1.2.001.00001", "U_venda_futura" to null, "PedidoContrato" to 10,
        "U_TX_DocTypeRef" to 17, "U_TX_DocEntryRef" to 10, "PedidoStatus" to "C", "PedidoCancelado" to "N",
        "Pago" to "100.00", "PagamentosInvalidos" to 0, "Apropriado" to "0.00", "ApropriacoesInvalidas" to 0, "Parcelas" to 1, "NaoQuitadas" to 0, "ParcelasInvalidas" to 0,
        "PagoParcelas" to "100.00", "Conciliacoes" to 1, "OutrasConciliacoes" to 0, "Devolvido" to 0,
    )

    @Test
    fun `consulta usa contrato parametrizado e conserva valores e condicoes`() {
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), eq(mapOf("contrato" to 1)), eq(5000))).thenReturn(QueryResponse(rows = listOf(linha())))
        val snapshot = CandidatosVinculoAdiantamentoService(odbc).consultar(1).single()
        assertEquals(0, snapshot.pago.compareTo(BigDecimal("100.00")))
        assertFalse(snapshot.outroPedidoAberto)
        assertTrue(snapshot.candidato(true).parcelasQuitadas)
        assertFalse(snapshot.candidato(false).invoice)
        assertEquals("1.1.2.001.00001" to "1.1.2.001.00001", snapshot.candidato(true).let { it.contaControle to it.contaCliente })
        assertEquals("", snapshotCandidato(linha() + ("ContaCliente" to null)).contaCliente)
    }

    @Test
    fun `pedido estranho desconhecido e considerado aberto ate prova em contrario`() {
        assertTrue(snapshotCandidato(linha() + mapOf("U_TX_DocEntryRef" to 11, "PedidoStatus" to null)).outroPedidoAberto)
        assertTrue(snapshotCandidato(linha() + mapOf("U_TX_DocEntryRef" to null)).outroPedidoAberto)
        assertFalse(snapshotCandidato(linha() + mapOf("U_TX_DocEntryRef" to 11, "PedidoStatus" to "C")).outroPedidoAberto)
    }

    @Test
    fun `campos ausentes, malformados ou estados desconhecidos nao viram elegiveis`() {
        assertThrows<IllegalStateException> { snapshotCandidato(linha() - "Pago") }
        assertThrows<NumberFormatException> { snapshotCandidato(linha() + ("U_venda_futura" to "invalido")) }
        assertThrows<IllegalStateException> { snapshotCandidato(linha() + ("CANCELED" to "?")) }
        assertFalse(snapshotCandidato(linha() + ("Parcelas" to 0)).candidato(true).parcelasQuitadas)
        assertFalse(snapshotCandidato(linha() + ("ParcelasInvalidas" to 1)).candidato(true).parcelasQuitadas)
        assertThrows<IllegalStateException> { snapshotCandidato(linha() + ("PagamentosInvalidos" to 1)) }
        assertThrows<IllegalStateException> { snapshotCandidato(linha() + ("ApropriacoesInvalidas" to 1)) }
    }

    @Test
    fun `evidencia de fatura vem do lancamento contabil e do pagamento`() {
        val comLancamento = snapshotCandidato(linha() + mapOf("TransId" to 99, "LancamentoExiste" to 1))
        assertEquals(EvidenciaFaturaAdiantamento(99, true, true), comLancamento.evidenciaFatura())
        val semLancamento = snapshotCandidato(linha() + mapOf("TransId" to 99, "LancamentoExiste" to 0))
        assertFalse(semLancamento.evidenciaFatura().lancamentoExiste)
        assertEquals(null, snapshotCandidato(linha()).evidenciaFatura().transId)
        assertFalse(snapshotCandidato(linha() + ("Pago" to "10.00")).evidenciaFatura().pago)
        val sql = requireNotNull(javaClass.getResource("/odbc/vinculo-adiantamentos-candidatos.sql")).readText()
        assertTrue(sql.contains("LEFT JOIN \"OJDT\" J ON J.\"TransId\" = D.\"TransId\""))
    }

    @Test
    fun `consulta restringe candidatos ao cliente e filial e usa recebimentos ativos`() {
        val sql = requireNotNull(javaClass.getResource("/odbc/vinculo-adiantamentos-candidatos.sql")).readText()
        assertTrue(sql.contains("D.\"CardCode\" = C.\"U_cardCode\""))
        assertTrue(sql.contains("D.\"BPLId\" = C.\"U_filial\""))
        assertTrue(sql.contains("C.\"DocEntry\" = :contrato"))
        assertTrue(sql.contains("R.\"Canceled\" = 'N'"))
        assertTrue(sql.contains("L.\"InvType\" = '203'"))
    }
}
