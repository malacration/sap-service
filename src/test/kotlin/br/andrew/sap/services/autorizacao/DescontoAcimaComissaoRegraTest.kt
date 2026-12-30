package br.andrew.sap.services.autorizacao

import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.services.pricing.AvaliacaoDesconto
import br.andrew.sap.services.pricing.LiberacaoDescontoService
import br.andrew.sap.services.pricing.LimiteDescontoService
import br.andrew.sap.services.pricing.ModoLimiteDesconto
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class DescontoAcimaComissaoRegraTest {

    private val acima = AvaliacaoDesconto("A", 3, "1", BigDecimal("12.00"), BigDecimal("17.00"))
    private val pedido = Document("C0001", null, listOf(), "2")

    private fun limite(modo: ModoLimiteDesconto, resultado: List<AvaliacaoDesconto>) = mock<LimiteDescontoService>().also {
        whenever(it.modo).doReturn(modo)
        whenever(it.acimaDoLimite(any())).doReturn(resultado)
        whenever(it.avaliarDocumento(any())).doReturn(resultado)
    }

    @Test
    fun `em modo log nunca retem, mesmo acima do teto`() {
        assertFalse(DescontoAcimaComissaoRegra(limite(ModoLimiteDesconto.LOG, listOf(acima))).avalia(pedido))
    }

    @Test
    fun `em modo bloqueio retem so acima do teto`() {
        assertTrue(DescontoAcimaComissaoRegra(limite(ModoLimiteDesconto.BLOQUEIO, listOf(acima))).avalia(pedido))
        assertFalse(DescontoAcimaComissaoRegra(limite(ModoLimiteDesconto.BLOQUEIO, listOf())).avalia(pedido))
    }

    @Test
    fun `falha ao ler a comissao retem so em bloqueio`() {
        val falha = { modo: ModoLimiteDesconto -> mock<LimiteDescontoService>().also {
            whenever(it.modo).doReturn(modo)
            whenever(it.acimaDoLimite(any())).thenThrow(RuntimeException("sem tabela"))
        } }
        assertTrue(DescontoAcimaComissaoRegra(falha(ModoLimiteDesconto.BLOQUEIO)).avalia(pedido))
        assertFalse(DescontoAcimaComissaoRegra(falha(ModoLimiteDesconto.LOG)).avalia(pedido))
    }

    @Test
    fun `aprovacao de desconto grava o registro e marca o documento`() {
        val registro = mock<LiberacaoDescontoService>()
        val lib = br.andrew.sap.model.sistema.LiberacaoDesconto("abc", "n", "DESCONTO_ACIMA_COMISSAO", "PEDIDO", null,
            "C0001", "2", "gerente", "gerente", "vendedor", "vendedor", "2026-12-16", "10:00:00", "CONSUMIDA", "A")
        whenever(registro.montar(any(), any(), anyOrNull(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), anyOrNull(), any())).doReturn(lib)
        whenever(registro.registrar(any())).doReturn(lib)
        val service = AprovacaoDescontoService(limite(ModoLimiteDesconto.BLOQUEIO, listOf(acima)), registro)
        val autorizacao = Autorizacao("PEDIDO_VENDA", DescontoAcimaComissaoRegra.MOTIVO, "C0001", "{}").also {
            it.Code = 12; it.U_solicitante = "vendedor"
        }
        val doc = OrderSales("C0001", null, listOf())

        assertEquals("abc", service.preparar(autorizacao, doc, "PEDIDO", "gerente").U_lib_desconto)
        val itens = argumentCaptor<List<AvaliacaoDesconto>>()
        verify(registro).montar(any(), any(), anyOrNull(), any(), anyOrNull(), any(), any(), itens.capture(), anyOrNull(), anyOrNull(), any())
        assertEquals(listOf(acima), itens.firstValue)
    }

    @Test
    fun `aprovacao de outro motivo nao grava registro`() {
        val registro = mock<LiberacaoDescontoService>()
        val service = AprovacaoDescontoService(limite(ModoLimiteDesconto.BLOQUEIO, listOf(acima)), registro)
        val doc = OrderSales("C0001", null, listOf())
        service.preparar(Autorizacao("PEDIDO_VENDA", "CLIENTE_EM_ATRASO", "C0001", "{}"), doc, "PEDIDO", "gerente")
        assertNull(doc.U_lib_desconto)
        verify(registro, never()).registrar(any())
    }

    @Test
    fun `itens do registro levam teto e desconto de cada linha`() {
        assertEquals("A;tabela=3;comissao=1;teto=12.00;desconto=17.00", LiberacaoDescontoService.itens(listOf(acima)))
    }

    @Test
    fun `aprovacao grava teto liberado nunca nulo e deixa a liberacao ativa ate ligar ao documento`() {
        val registro = mock<LiberacaoDescontoService>()
        val lib = br.andrew.sap.model.sistema.LiberacaoDesconto("abc", "n", "DESCONTO_ACIMA_COMISSAO", "PEDIDO", null,
            "C0001", "2", "gerente", "gerente", "vendedor", "vendedor", "2026-12-16", "10:00:00", "ATIVA", "A")
        whenever(registro.montar(any(), any(), anyOrNull(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), anyOrNull(), any())).doReturn(lib)
        whenever(registro.registrar(any())).doReturn(lib)
        val outro = AvaliacaoDesconto("B", 3, "1", BigDecimal("12.00"), BigDecimal("14.50"))
        val service = AprovacaoDescontoService(limite(ModoLimiteDesconto.BLOQUEIO, listOf(acima, outro)), registro)
        val autorizacao = Autorizacao("PEDIDO_VENDA", DescontoAcimaComissaoRegra.MOTIVO, "C0001", "{}").also { it.Code = 12 }

        service.preparar(autorizacao, OrderSales("C0001", null, listOf()), "PEDIDO", "gerente")

        val teto = argumentCaptor<Double>()
        val status = argumentCaptor<String>()
        verify(registro).montar(any(), any(), anyOrNull(), any(), anyOrNull(), any(), any(), any(), teto.capture(), anyOrNull(), status.capture())
        assertEquals(17.0, teto.firstValue)
        assertEquals("ATIVA", status.firstValue)

        service.vincular("abc", "PEDIDO", OrderSales("C0001", null, listOf()).also { it.docEntry = 991 })
        verify(registro).vincular("abc", "PEDIDO", 991)
    }

    @Test
    fun `U_lib_desconto que chega no JSON e ignorado, mas sai no envio ao SAP`() {
        val mapper = br.andrew.sap.infrastructure.odata.OData().mapper
        val lido = mapper.readValue("""{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"U_lib_desconto":"de-outro-pedido"}""", OrderSales::class.java)
        assertNull(lido.U_lib_desconto)

        lido.U_lib_desconto = "abc"
        assertTrue(mapper.writeValueAsString(lido).contains("\"U_lib_desconto\":\"abc\""))
    }
}
