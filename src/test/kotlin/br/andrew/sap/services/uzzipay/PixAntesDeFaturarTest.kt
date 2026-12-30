package br.andrew.sap.services.uzzipay

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.uzzipay.SituacaoBaixaPix
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class PixAntesDeFaturarTest {
    private val odbc = mock<OdbcClient>()
    private val adiantamentos = mock<DownPaymentService>()
    private val pix = mock<PixPaymentVerificationService>()
    private val trava = travaLocal()
    private val conferencia = PixAntesDeFaturar(odbc, adiantamentos, pix, trava)

    init {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(mapOf("Pedido" to 7, "Adiantamento" to 10))))
        adiantamento("bost_Open")
    }

    private fun adiantamento(situacao: String) {
        whenever(adiantamentos.getById(10)).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"TEST","DocEntry":10,"DocNum":"654","BPL_IDAssignedToInvoice":"1","DocumentStatus":"$situacao",
                "DocumentInstallments":[{"InstallmentId":1,"Total":82.0,"U_pix_reference":"ref-1"}]}""")))
    }

    private fun situacao(valor: SituacaoBaixaPix?) =
        whenever(pix.conferirManualmente(any(), any())).thenReturn(Transaction("tx").also { it.situacaoBaixa = valor })

    @Test
    fun `so a baixa sem confirmacao segura o faturamento`() {
        for (valor in listOf(null, SituacaoBaixaPix.BAIXADO, SituacaoBaixaPix.CONCILIACAO_MANUAL)) {
            situacao(valor)
            assertEquals(emptyMap<Int, List<String>>(), conferencia.conferir(listOf(7)))
        }
        situacao(SituacaoBaixaPix.PENDENTE)
        assertEquals(mapOf(7 to listOf("654")), conferencia.conferir(listOf(7)))
    }

    @Test
    fun `banco fora do ar nao segura o faturamento`() {
        whenever(pix.conferirManualmente(any(), any())).thenThrow(IllegalStateException("fora do ar"))
        assertEquals(emptyMap<Int, List<String>>(), conferencia.conferir(listOf(7)))
    }

    @Test
    fun `adiantamento que fechou depois da selecao e pedido sem PIX nao vao ao banco`() {
        adiantamento("bost_Close")
        assertEquals(emptyMap<Int, List<String>>(), conferencia.conferir(listOf(7)))
        assertEquals(emptyMap<Int, List<String>>(), conferencia.conferir(emptyList()))
        verifyNoInteractions(pix)
    }

    @Test
    fun `operacao PIX em andamento no pedido pede para tentar de novo`() {
        trava.executarPixPedido(7) { assertThrows<ContratoOcupadoException> { conferencia.conferir(listOf(7)) } }
        verifyNoInteractions(pix)
    }

    @Test
    fun `PIX ja recebido a mao na nota nao vai ao banco nem segura o faturamento`() {
        whenever(pix.recebimentoManual(any())).thenReturn("66913")
        assertEquals(emptyMap<Int, List<String>>(), conferencia.conferir(listOf(7)))
        verify(pix, never()).conferirManualmente(any(), any())
    }
}
