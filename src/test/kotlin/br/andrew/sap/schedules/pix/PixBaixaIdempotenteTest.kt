package br.andrew.sap.schedules.pix

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.exceptions.PixPaymentAmountExceededException
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.AccountsReceivableService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService.Resultado
import br.andrew.sap.services.uzzipay.TransactionsPixService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class PixBaixaIdempotenteTest {
    private val odbc = mock<OdbcClient>()
    private val transacoes = mock<TransactionsPixService>()
    private val recebimentos = mock<AccountsReceivableService>()
    private val pix = PixPaymentVerificationService(transacoes, recebimentos, odbc, travaLocal())
    private val nota = Invoice("TEST", "2026-12-29", BPL_IDAssignedToInvoice = "1").also {
        it.docEntry = 10
        it.DocumentStatus = DocumentStatus.bost_Open
    }
    private val parcela = Installment(null, 20.0).also { it.InstallmentId = 1; it.U_pix_reference = "ref-teste" }
    private val consulta = PixPaymentVerificationService.Consulta(Transaction("tx-teste").also { it.paid = true; it.receivedAmount = 20.0 }, mock())

    @Test
    fun `recibo ativo impede nova baixa mesmo se houver cancelado`() {
        recibos("Y", "N")
        assertEquals(Resultado.BAIXADO, pix.baixarSePago(nota, parcela, consulta))
        verifyNoInteractions(recebimentos)
    }

    @Test
    fun `recibo cancelado exige conciliacao manual sem nova baixa`() {
        recibos("Y")
        assertEquals(Resultado.CONCILIACAO_MANUAL, pix.baixarSePago(nota, parcela, consulta))
        verifyNoInteractions(recebimentos)
    }

    @Test
    fun `recibo gravado apesar do timeout e encontrado pela consulta seguinte`() {
        banco(listOf(emptyList(), listOf("N")), "20.00")
        whenever(recebimentos.baixaPixBy(nota, parcela, consulta.transaction, consulta.conta))
            .thenThrow(IllegalStateException("timeout após a gravação"))
        assertThrows<IllegalStateException> { pix.baixarSePago(nota, parcela, consulta) }
        assertEquals(Resultado.BAIXADO, pix.baixarSePago(nota, parcela, consulta))
        verify(recebimentos).baixaPixBy(nota, parcela, consulta.transaction, consulta.conta)
    }

    private fun recibos(vararg cancelados: String) {
        banco(listOf(cancelados.toList()), "20.00")
    }

    /** Cada leitura de recebimentos usa a próxima lista; a última se repete. */
    private fun banco(leituras: List<List<String>>, vararg saldos: String) {
        val recibos = leituras.toMutableList()
        val restantes = saldos.toMutableList()
        fun <T> MutableList<T>.proximo() = if (size > 1) removeAt(0) else first()
        whenever(odbc.consultar(any(), any(), any())).thenAnswer { chamada ->
            if ("nota" in chamada.getArgument<Map<String, Any?>>(1))
                QueryResponse(rows = listOf(mapOf("Parcela" to "1", "Saldo" to restantes.proximo())))
            else QueryResponse(rows = recibos.proximo().map { mapOf("Cancelado" to it) })
        }
    }

    @Test
    fun `pago acima do saldo vai para conciliacao com o excedente e nao grava recebimento`() {
        banco(listOf(emptyList()), "12.5")
        assertEquals(Resultado.CONCILIACAO_MANUAL, pix.baixarSePago(nota, parcela, consulta))
        assertEquals("PIX pago acima do saldo: recebido 20,00, saldo 12,50, excedente 7,50.", parcela.U_pix_conciliacao)
        verifyNoInteractions(recebimentos)
    }

    /** Parcela de 20,00 vencida, com o PIX cobrando os juros no proprio codigo (campo 54). */
    private fun comJuros(recebido: Double, codigo: String? = "540521.50") {
        parcela.U_pix_textContent = codigo
        consulta.transaction.receivedAmount = recebido
    }

    @Test
    fun `parcela vencida paga com os juros do codigo e baixada uma vez pelo valor recebido`() {
        comJuros(21.5)
        banco(listOf(emptyList(), listOf("N")), "20", "0")
        repeat(2) { assertEquals(Resultado.BAIXADO, pix.baixarSePago(nota, parcela, consulta)) }
        verify(recebimentos).baixaPixBy(nota, parcela, consulta.transaction, consulta.conta)
        assertEquals(null, parcela.U_pix_conciliacao)
    }

    @Test
    fun `codigo ilegivel deixa a decisao com o SAP`() {
        comJuros(21.5, codigo = null)
        banco(listOf(emptyList()), "20")
        assertEquals(Resultado.BAIXADO, pix.baixarSePago(nota, parcela, consulta))
        verify(recebimentos).baixaPixBy(nota, parcela, consulta.transaction, consulta.conta)
    }

    @Test
    fun `juros com o saldo reduzido por outro pagamento ou acima do codigo vao para conciliacao`() {
        comJuros(21.5)
        banco(listOf(emptyList()), "15")
        assertEquals(Resultado.CONCILIACAO_MANUAL, pix.baixarSePago(nota, parcela, consulta))
        assertEquals("PIX pago acima do saldo: recebido 21,50, saldo 15,00, excedente 6,50.", parcela.U_pix_conciliacao)
        comJuros(21.51)
        banco(listOf(emptyList()), "20")
        assertEquals(Resultado.CONCILIACAO_MANUAL, pix.baixarSePago(nota, parcela, consulta))
        verifyNoInteractions(recebimentos)
    }

    @Test
    fun `juros que o SAP recusar vao para conciliacao`() {
        comJuros(21.5)
        banco(listOf(emptyList()), "20")
        whenever(recebimentos.baixaPixBy(nota, parcela, consulta.transaction, consulta.conta))
            .thenAnswer { throw PixPaymentAmountExceededException(20.0, 21.5, RuntimeException("recusa")) }
        assertEquals(Resultado.CONCILIACAO_MANUAL, pix.baixarSePago(nota, parcela, consulta))
        assertEquals("PIX pago acima do saldo: recebido 21,50, saldo 20,00, excedente 1,50.", parcela.U_pix_conciliacao)
    }

    @Test
    fun `saldo reduzido pelo proprio recebimento nao vira excedente`() {
        banco(listOf(emptyList(), listOf("N")), "0")
        assertEquals(Resultado.BAIXADO, pix.baixarSePago(nota, parcela, consulta))
        assertEquals(null, parcela.U_pix_conciliacao)
    }

    @Test
    fun `recusa do SAP por valor so encerra quando o saldo relido confirma o excedente`() {
        whenever(recebimentos.baixaPixBy(nota, parcela, consulta.transaction, consulta.conta))
            .thenAnswer { throw PixPaymentAmountExceededException(20.0, 20.0, RuntimeException("recusa")) }
        banco(listOf(emptyList()), "20", "15")
        assertEquals(Resultado.CONCILIACAO_MANUAL, pix.baixarSePago(nota, parcela, consulta))
        banco(listOf(emptyList()), "20")
        assertThrows<PixPaymentAmountExceededException> { pix.baixarSePago(nota, parcela, consulta) }
    }

    @Test
    fun `consulta manual devolve o que houve com a baixa`() {
        whenever(transacoes.getContaBy(nota)).thenReturn(mock())
        whenever(transacoes.getBy("ref-teste")).thenReturn(consulta.transaction)
        fun situacao() = JacksonMappers.kotlin().valueToTree<tools.jackson.databind.JsonNode>(pix.conferirManualmente(nota, parcela))
            .get("situacaoBaixa").let { if (it.isNull) null else it.asString() }
        banco(listOf(emptyList()), "20")
        assertEquals("BAIXADO", situacao())
        recibos("Y")
        assertEquals("CONCILIACAO_MANUAL", situacao())
        banco(listOf(emptyList()), "20")
        whenever(recebimentos.baixaPixBy(any(), any(), any(), any(), anyOrNull())).thenThrow(IllegalStateException("timeout"))
        assertEquals("PENDENTE", situacao())
        consulta.transaction.paid = false
        assertEquals(null, situacao())
    }

    @Test
    fun `pix de pedido ja faturado grava no recebimento o aviso com nota e adiantamento`() {
        val adiantamento = DownPayment("TEST", "2026-12-29", BPL_IDAssignedToInvoice = "1").also {
            it.docEntry = 11; it.docNum = "654"; it.DocumentStatus = DocumentStatus.bost_Open
            it.U_TX_DocTypeRef = 17; it.U_TX_DocEntryRef = 987
        }
        var notas = listOf(mapOf("Nota" to 321, "Encerrado" to 1, "EmAberto" to 80))
        whenever(odbc.consultar(any(), any(), any())).thenAnswer {
            val parametros = it.getArgument<Map<String, Any?>>(1)
            when {
                "adiantamento" in parametros -> QueryResponse(rows = listOf(mapOf("Parcela" to 1, "Saldo" to 20)))
                parametros["pedido"] == 987 -> QueryResponse(rows = notas)
                else -> QueryResponse()
            }
        }
        assertEquals(Resultado.BAIXADO, pix.baixarSePago(adiantamento, parcela, consulta))
        notas = emptyList()
        assertEquals(Resultado.BAIXADO, pix.baixarSePago(adiantamento, parcela, consulta))
        verify(recebimentos).baixaPixBy(adiantamento, parcela, consulta.transaction, consulta.conta, "[PIX-CONCILIAR] PIX recebido " +
            "depois do faturamento do pedido. Adiantamento 654, nota 321. Abater na nota ou devolver ao cliente.")
        verify(recebimentos).baixaPixBy(adiantamento, parcela, consulta.transaction, consulta.conta, null)
    }

    @Test
    fun `pix entre duas notas do pedido avisa so quando o restante nao usa todo o adiantamento`() {
        val adiantamento = DownPayment("TEST", "2026-12-29", BPL_IDAssignedToInvoice = "1").also {
            it.docEntry = 11; it.docNum = "654"; it.DocumentStatus = DocumentStatus.bost_Open
            it.U_TX_DocTypeRef = 17; it.U_TX_DocEntryRef = 987
        }
        fun nota(numero: Int, aberto: Any) = mapOf("Nota" to numero, "Encerrado" to 0, "EmAberto" to aberto)
        fun aviso(comprometido: String, restante: String, vararg notas: Map<String, Any>): String? {
            whenever(odbc.consultar(any(), any(), any())).thenAnswer {
                val parametros = it.getArgument<Map<String, Any?>>(1)
                when {
                    "adiantamento" in parametros -> QueryResponse(rows = listOf(mapOf("Parcela" to 1, "Saldo" to 20)))
                    "ValorComprometido" in it.getArgument<String>(0) ->
                        QueryResponse(rows = listOf(mapOf("ValorComprometido" to comprometido, "ValorEmAberto" to restante)))
                    "pedido" in parametros -> QueryResponse(rows = notas.toList())
                    else -> QueryResponse()
                }
            }
            org.mockito.kotlin.clearInvocations(recebimentos)
            assertEquals(Resultado.BAIXADO, pix.baixarSePago(adiantamento, parcela, consulta))
            val gravado = org.mockito.kotlin.nullableArgumentCaptor<String>()
            verify(recebimentos).baixaPixBy(eq(adiantamento), eq(parcela), eq(consulta.transaction), eq(consulta.conta), gravado.capture())
            return gravado.lastValue
        }
        assertEquals("[PIX-CONCILIAR] Sobram R$ 80,00 deste PIX depois do que falta faturar no pedido. Adiantamento 654. " +
            "Abater na nota já emitida ou devolver ao cliente: nota 321.", aviso("100.00", "20.00", nota(320, 0), nota(321, "80.00")))
        assertEquals(null, aviso("20.00", "20.00", nota(321, "80.00")))
        assertEquals(null, aviso("20.00", "19.95", nota(321, "80.00")), "arredondamento")
        assertEquals(null, aviso("100.00", "0.00"), "nenhuma nota saiu")
    }

    @Test
    fun `sem conseguir ler o saldo nao baixa nem encerra`() {
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse())
        assertThrows<IllegalStateException> { pix.baixarSePago(nota, parcela, consulta) }
        verifyNoInteractions(recebimentos)
    }

    @Test
    fun `PIX pago com o valor ja recebido a mao na nota vai para conciliacao sem segundo recebimento`() {
        val adiantamento = JacksonMappers.springHttpConverter().mapper.readValue("""{"CardCode":"TEST","DocEntry":30,"BPL_IDAssignedToInvoice":"1",
            "DocumentStatus":"bost_Open","U_TX_DocTypeRef":17,"U_TX_DocEntryRef":20}""", DownPayment::class.java)
        whenever(odbc.consultar(any(), any(), any())).thenAnswer {
            val sql = it.getArgument<String>(0)
            QueryResponse(rows = when {
                "APLICADO" in sql -> listOf(mapOf("Recebimento" to 84338, "Numero" to 66913))
                "Saldo" in sql -> listOf(mapOf("Parcela" to "1", "Saldo" to "20.00"))
                else -> emptyList()
            })
        }
        assertEquals(Resultado.CONCILIACAO_MANUAL, pix.baixarSePago(adiantamento, parcela, consulta))
        assertEquals("PIX pago no banco, mas o recebimento 66913 já foi feito à mão na nota, no mesmo valor.", parcela.U_pix_conciliacao)
        verifyNoInteractions(recebimentos)
    }
}
