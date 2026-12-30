package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.VinculoAdiantamentoLog
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class VinculoAdiantamentoBatchFactoryTest {
    private val downPayments = mock<DownPaymentService>()
    private val factory = VinculoAdiantamentoBatchFactory(downPayments, mock<CreditNotesService>(), mock<VinculoAdiantamentoLogService>())
    private val novo = Document("C1", "2027-01-01", listOf(), "1").also { it.docEntry = 2; it.docNum = "22"; it.DocTotal = "100.00" }
    private val antigo = Document("C1", "2027-01-01", listOf(), "1").also { it.docEntry = 3; it.docNum = "33" }
    private val log = VinculoAdiantamentoLog("codigo", 1, "SUBSTITUICAO", 2, 22, BigDecimal("100"),
        "[3]", BigDecimal("100"), BigDecimal.ZERO, "Nome", "7", "2026-12-16", "17:00")

    @Test
    fun `monta vinculo, desvinculo, devolucao e auditoria no mesmo changeset`() {
        whenever(downPayments.devolucaoAdiantamentoVendaFutura(any())).thenAnswer { CreditNotes(it.arguments[0] as Document) }
        val itens = factory.montar(1, novo, listOf(antigo), log).toList()
        assertEquals(listOf(BatchMethod.PATCH, BatchMethod.PATCH, BatchMethod.POST, BatchMethod.POST), itens.map { it.method })
        assertTrue(itens[1].payload is DownPaymentUnsetVendaFutura)
        val payload = JacksonMappers.kotlin().readTree(JacksonMappers.kotlin().writeValueAsString(itens[0].payload))
        assertEquals(1, payload.get("U_venda_futura").intValue())
        assertFalse(payload.has("Id"))
        assertTrue(payload.get("Comments").textValue().contains("DocEntry 3"))
        val devolucao = itens[2].payload as CreditNotes
        assertEquals(1, devolucao.SequenceCode)
        assertEquals(3, devolucao.U_TX_DocEntryRef)
        assertEquals(203, devolucao.U_TX_DocTypeRef)
        val auditoria = itens[3].payload as VinculoAdiantamentoLog
        assertEquals("SUBSTITUICAO", auditoria.U_Tipo)
        assertEquals("[{\"docEntry\":3,\"docNum\":\"33\"}]", auditoria.U_Antigos)
        assertEquals(0, auditoria.U_NovoValor!!.compareTo(BigDecimal("100.00")))
    }

    @Test
    fun `recusa duplicados e auditoria de outro contrato`() {
        assertThrows<IllegalArgumentException> { factory.montar(1, novo, listOf(antigo, antigo), log) }
        assertThrows<IllegalArgumentException> { factory.montar(2, novo, emptyList(), log) }
    }

    @Test
    fun `comentario do adiantamento novo cabe em 254 caracteres e mantem a identificacao do vinculo`() {
        whenever(downPayments.devolucaoAdiantamentoVendaFutura(any())).thenAnswer { CreditNotes(it.arguments[0] as Document) }
        novo.comments = "PIX pago ".repeat(40)
        val antigos = (3..12).map { e -> Document("C1", "2027-01-01", listOf(), "1").also { it.docEntry = e; it.docNum = "${e}0" } }
        val itens = factory.montar(1, novo, antigos, log).toList()
        val comentario = JacksonMappers.kotlin().readTree(JacksonMappers.kotlin().writeValueAsString(itens[0].payload))
            .get("Comments").textValue()
        assertTrue(comentario.length <= 254, "${comentario.length}")
        assertTrue(comentario.contains("Vinculado ao contrato 1"))
        itens.filter { it.payload is CreditNotes }.forEach { assertTrue((it.payload as CreditNotes).journalMemo!!.length <= 50) }

        assertEquals("ok; Vinculado", comentarioVinculo(" ok ", "Vinculado"))
        assertEquals("Vinculado", comentarioVinculo(null, "Vinculado"))
        assertEquals(254, comentarioVinculo("x", "y".repeat(300)).length)
    }
}
