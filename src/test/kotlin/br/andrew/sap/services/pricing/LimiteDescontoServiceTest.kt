package br.andrew.sap.services.pricing

import br.andrew.sap.model.comercial.PrazoPagamentoDto
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sistema.Comissao
import br.andrew.sap.services.comercial.PrazoPagamentoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class LimiteDescontoServiceTest {

    private val comissoes = mock<ComissaoService>()
    private val prazos = mock<PrazoPagamentoService>()
    private val service = LimiteDescontoService(comissoes, prazos)

    init {
        whenever(comissoes.getByIdTabela(any())).doReturn(Comissao("1", 5.0).also { it.U_desconto = 12.0 })
        whenever(prazos.getByTabelaParaContrato(any())).doReturn(listOf(PrazoPagamentoDto("15", "30 dias", "1", "3", 5.0, 2.0)))
    }

    private fun linha(base: Double, negociado: Double, desconto: Double = 0.0, tabela: Int? = 3) =
        Product("A", "10", negociado.toString(), 0).also {
            it.U_idTabela = tabela; it.U_preco_base = base; it.U_preco_negociado = negociado; it.DiscountPercent = desconto
        }

    private fun pedido(vararg linhas: Product, condicao: Int? = 15) =
        Document("C0001", null, linhas.toList(), "2").also { it.paymentGroupCode = condicao }

    @Test
    fun `desconto efetivo sobre o preco com a condicao`() {
        // 100 x 0,95 x 1,02 = 96,90; 85,27 / 96,90 = 0,88 -> 12,00%
        assertEquals(BigDecimal("12.00"), service.descontoEfetivo(100.0, 5.0, 2.0, 85.272))
        assertEquals(BigDecimal("0.00"), service.descontoEfetivo(100.0, 5.0, 2.0, 96.9))
        assertEquals(BigDecimal("-3.20"), service.descontoEfetivo(100.0, 5.0, 2.0, 100.0), "agio e negativo")
    }

    @Test
    fun `exatamente no teto passa, 0,02 acima nao`() {
        assertFalse(service.avaliarDocumento(pedido(linha(100.0, 85.272, 12.0))).single().acimaDoLimite)
        assertTrue(service.avaliarDocumento(pedido(linha(100.0, 85.25, 12.02))).single().acimaDoLimite)
    }

    @Test
    fun `desconto escondido no preco com DiscountPercent zerado e pego`() {
        val a = service.avaliarDocumento(pedido(linha(100.0, 80.0, 0.0))).single()
        assertEquals(BigDecimal("17.44"), a.desconto)
        assertTrue(a.acimaDoLimite)
    }

    @Test
    fun `condicao que nao existe na tabela usa so o DiscountPercent`() {
        val a = service.avaliarDocumento(pedido(linha(100.0, 80.0, 3.0), condicao = 99)).single()
        assertEquals(BigDecimal("3.00"), a.desconto)
    }

    @Test
    fun `retirada de venda futura e linha sem tabela ou sem preco ficam de fora`() {
        assertTrue(service.avaliarDocumento(pedido(linha(100.0, 50.0)).also { it.U_venda_futura = 10 }).isEmpty())
        assertTrue(service.avaliarDocumento(pedido(linha(100.0, 50.0, tabela = null))).isEmpty())
        assertTrue(service.avaliarDocumento(pedido(linha(0.0, 50.0))).isEmpty())
    }

    @Test
    fun `comissao sem U_desconto tem teto zero`() {
        whenever(comissoes.getByIdTabela(any())).doReturn(Comissao("2", 5.0))
        assertTrue(service.avaliarDocumento(pedido(linha(100.0, 96.0, 1.0))).single().acimaDoLimite)
    }

    @Test
    fun `comissao e condicao sao lidas uma vez por tabela`() {
        service.avaliarDocumento(pedido(linha(100.0, 90.0), linha(100.0, 91.0), linha(100.0, 92.0)))
        verify(comissoes, times(1)).getByIdTabela(3)
        verify(prazos, times(1)).getByTabelaParaContrato(3)
    }

    @Test
    fun `modo padrao e log`() {
        assertEquals(ModoLimiteDesconto.LOG, service.modo)
        assertEquals(ModoLimiteDesconto.BLOQUEIO, LimiteDescontoService(comissoes, prazos, "bloqueio").modo)
        assertEquals(ModoLimiteDesconto.LOG, LimiteDescontoService(comissoes, prazos, "qualquer").modo)
    }
}
