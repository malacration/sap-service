package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.devolucao.Reclassificacao
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class DesfazSaldoReapropriadoServiceTest {
    private val apropriacao = mock<ApropriacaoDevolucaoService>()
    private val batch = mock<BatchService>()
    private val service = DesfazSaldoReapropriadoService(apropriacao, AcoesDevolucaoServiceLayer(mock(), mock(), mock()), batch, mock())

    private fun plano(operacao: String?, bloqueios: List<Bloqueio> = listOf()) = PlanoApropriacao(SituacaoApropriacao.APROPRIADA, 42, "VFEC",
        ApropriacaoPlano(500, "500", null, 9, BigDecimal("60"), operacao), listOf(SaquePlano(500, 10, "10", BigDecimal("60"))),
        7, listOf(), listOf(), listOf(), "2026-12-22", bloqueios)

    @Test
    fun `cancela conciliacao e apropriacao e volta para VFET num lote so`() {
        whenever(apropriacao.planejar(1, 42, "VFEC")).doReturn(plano("SAP-ORIN-1"))
        assertEquals(listOf(10), service.desfazer(1, Reclassificacao(42, "VFEC")) { })
        val lote = argumentCaptor<BatchList>()
        verify(batch).run(lote.capture())
        val corpos = lote.firstValue.map { it.payload }
        assertEquals(AcoesDevolucaoServiceLayer.corpoCancelarConciliacao(7), corpos[0])
        assertEquals(AcoesDevolucaoServiceLayer.corpoCancelarNota(500, "2026-12-22"), corpos[1])
        assertTrue(corpos[2] is UpdateTransactionCode)
    }

    @Test
    fun `apropriacao original ou plano bloqueado nao e desfeito`() {
        whenever(apropriacao.planejar(1, 42, "VFEC")).doReturn(plano(null), plano("SAP-ORIN-1", listOf(Bloqueio("PERIODO_FECHADO", "fechado"))))
        repeat(2) { assertThrows<IllegalStateException> { service.desfazer(1, Reclassificacao(42, "VFEC")) { } } }
        verify(batch, never()).run(any<BatchList>())
    }

    @Test
    fun `mes bloqueado cancela tudo e deixa o codigo como esta`() {
        whenever(apropriacao.planejar(1, 42, "VFEC")).doReturn(plano("SAP-ORIN-1"))
        whenever(apropriacao.mesBloqueado(42)).doReturn(true)
        service.desfazer(1, Reclassificacao(42, "VFEC")) { }
        val lote = argumentCaptor<BatchList>()
        verify(batch).run(lote.capture())
        assertEquals(listOf(AcoesDevolucaoServiceLayer.corpoCancelarConciliacao(7), AcoesDevolucaoServiceLayer.corpoCancelarNota(500, "2026-12-22")),
            lote.firstValue.map { it.payload })
    }
}
