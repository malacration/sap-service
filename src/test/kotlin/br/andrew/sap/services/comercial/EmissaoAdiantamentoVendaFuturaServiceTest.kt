package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.documents.DownPaymentService
import java.math.BigDecimal
import java.time.LocalDate

class EmissaoAdiantamentoVendaFuturaServiceTest {
    private fun linha(entry: Int, total: String, pago: String, devolvido: Int = 0, cancelado: String = "N") =
        AdiantamentoContrato(entry, entry, "2027-01-01", BigDecimal(total), cancelado, "O",
            BigDecimal(pago), BigDecimal.ZERO, devolvido)

    @Test
    fun `saldo considera valor cheio dos validos e apenas pago dos devolvidos`() {
        val previa = previaEmissao(BigDecimal("1000.00"), listOf(
            linha(1, "400", "0"),
            linha(2, "300", "100", devolvido = 1),
            linha(3, "200", "50", devolvido = 1, cancelado = "Y")))
        assertEquals(0, previa.saldo.compareTo(BigDecimal("500.00")))
        assertEquals(listOf(ClasseAdiantamento.ABERTO, ClasseAdiantamento.DEVOLVIDO, ClasseAdiantamento.CANCELADO),
            previa.adiantamentos.map { it.classe })
    }

    @Test
    fun `emissao usa saldo e vencimento do ultimo valido apos excluir devolvido`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments, TravaContratoVendaFutura(redis))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.classificar(1)).thenReturn(listOf(
            linha(2, "300", "100", devolvido = 1).copy(DocDueDate = "2027-02-01"),
            linha(1, "400", "0").copy(DocDueDate = "2027-01-01")))

        service.emitir(1)

        verify(downPayments).createAdiantamentoBycontrato(any(), eq(0), eq(BigDecimal("500.00")), eq(LocalDate.parse("2027-01-01")), any())
    }

    @Test
    fun `nao emite saldo menor ou igual a um centavo`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments, TravaContratoVendaFutura(redis))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(1, "999.99", "0")))

        assertThrows<IllegalArgumentException> { service.emitir(1) }
        verify(downPayments, never()).createAdiantamentoBycontrato(any(), any(), any(), any(), any())
    }

    @Test
    fun `sem adiantamento valido usa condicao a partir de hoje`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments, TravaContratoVendaFutura(redis))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(1, "300", "100", devolvido = 1)))

        service.emitir(1)

        verify(downPayments).createAdiantamentoBycontrato(any(), eq(0), eq(BigDecimal("900.00")), isNull(), any())
    }

    @Test
    fun `vencimento yyyyMMdd das SQLQueries e aceito na emissao e na previa`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments, TravaContratoVendaFutura(redis))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(1, "400", "0").copy(DocDueDate = "20270315")))

        service.emitir(1)
        verify(downPayments).createAdiantamentoBycontrato(any(), eq(0), eq(BigDecimal("600.00")), eq(LocalDate.parse("2027-03-15")), any())
        assertEquals("2027-03-15", service.previa(1).adiantamentos.single().vencimento)
    }

    @Test
    fun `dataSap aceita os dois formatos`() {
        assertEquals(LocalDate.parse("2027-03-15"), dataSap("20270315"))
        assertEquals(LocalDate.parse("2027-03-15"), dataSap("2027-03-15T00:00:00"))
        assertEquals(LocalDate.parse("2027-03-15"), dataSap(" 2027-03-15 "))
    }

    @Test
    fun `vencimento do ultimo valido no passado vira condicao a partir de hoje`() {
        val hoje = LocalDate.parse("2026-12-16")
        assertEquals(null, vencimentoSaldo(LocalDate.parse("2026-10-01"), hoje))
        assertEquals(hoje, vencimentoSaldo(hoje, hoje))
        assertEquals(LocalDate.parse("2027-01-10"), vencimentoSaldo(LocalDate.parse("2027-01-10"), hoje))
        assertEquals(null, vencimentoSaldo(null, hoje))
    }

    @Test
    fun `ultimo valido vencido emite pela condicao e devolve o aviso do BankPlus`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments,
            TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>()))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(1, "400", "0").copy(DocDueDate = "2026-10-01")))
        whenever(downPayments.createAdiantamentoBycontrato(any(), eq(0), eq(BigDecimal("600.00")), isNull(), any()))
            .thenReturn(listOf("boleto nao registrado"))

        assertEquals(listOf("boleto nao registrado"), service.emitir(1).avisos)
    }
}
