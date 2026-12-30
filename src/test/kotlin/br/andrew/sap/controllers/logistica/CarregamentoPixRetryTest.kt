package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.PixPagoDoPedido
import br.andrew.sap.services.security.AuthService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.anything
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.net.SocketTimeoutException

class CarregamentoPixRetryTest {
    private val carregamentos = mock<CarregamentoService>()
    private val batch = mock<BatchService>()
    private val faturas = mock<InvoiceService>()
    private val controller = CarregamentoController(carregamentos, mock(), faturas, mock(), mock(), batch,
        mock(), mock(), mock(), mock(), mock(), true)
    private val pedidos = listOf(7, 8)
    private val pixInicial = mapOf(
        7 to listOf(pix(101, 5001, "80.00"), pix(102, 5002, "50.00")),
        8 to listOf(pix(201, 6001, "70.00")),
    )
    private val notas = listOf(nota(7, "130.00"), nota(8, "50.00"))
    private val lote = BatchList().also { lista -> notas.forEach { lista.add(BatchMethod.POST, it.second, faturas) } }

    private fun pix(id: Int, numero: Int, saldo: String) = PixPagoDoPedido(id, numero, BigDecimal(saldo))

    private fun nota(id: Int, abatimento: String): Pair<OrderSales, Document> {
        val pedido = OrderSales("C1", null, emptyList()).also { it.DocEntry = id.toString() }
        val nota = Document("C1", null, emptyList(), "1").also {
            it.downPaymentsToDraw = CarregamentoService.abatimentosDoPix(pixInicial.getValue(id), BigDecimal(abatimento))
        }
        return pedido to nota
    }

    private fun recusa(numero: Int, valor: String): BatchRecusadoException {
        val texto = "(7) Pedido com PIX pago: a nota tem que usar o adiantamento $numero, " +
            "no total de R$ $valor (o menor entre o saldo dos PIX do pedido e o total da nota)."
        return BatchRecusadoException("Pedido 999: 400 - $texto", BatchResponse(400, null, false, "-1", texto))
    }

    private fun abatimentos(nota: Document) = nota.downPaymentsToDraw.orEmpty().map { it.docEntry to it.grossAmountToDraw.toString() }

    private fun enviar(pix: Map<Int, List<PixPagoDoPedido>> = pixInicial) = controller.enviarNotas(5, lote, notas, pix)

    @Test
    fun `corrige somente a nota dona do PIX e usa os saldos novos do mais antigo ao mais recente`() {
        val novasLeituras = pixInicial + (7 to listOf(pix(101, 5001, "55.00"), pix(102, 5002, "50.00")))
        whenever(carregamentos.pixPagosPorPedido(pedidos)).thenReturn(novasLeituras)
        val tentativas = mutableListOf<List<List<Pair<Int?, String>>>>()
        val gravado = listOf(BatchResponse(201, null, true))
        doAnswer { invocation ->
            val itens = invocation.getArgument<BatchList>(0)
            tentativas += itens.map { abatimentos(it.payload as Document) }
            when (tentativas.size) {
                1 -> throw recusa(5002, "90,00")
                2 -> throw recusa(6001, "70,00")
                else -> gravado
            }
        }.whenever(batch).run(lote)

        assertEquals(gravado, enviar())
        assertEquals(listOf(
            listOf(listOf(101 to "80.00", 102 to "50.00"), listOf(201 to "50.00")),
            listOf(listOf(101 to "55.00", 102 to "35.00"), listOf(201 to "50.00")),
            listOf(listOf(101 to "55.00", 102 to "35.00"), listOf(201 to "70.00")),
        ), tentativas)
        verify(carregamentos, times(2)).pixPagosPorPedido(pedidos)
    }

    /** A regra que esta em producao: recusa se sobra saldo num PIX e a nota ainda tem a receber. */
    private fun travaAntiga(nota: Document, total: String, pix: List<PixPagoDoPedido>): BatchRecusadoException? {
        val usado = nota.downPaymentsToDraw.orEmpty().associate { it.docEntry to it.grossAmountToDraw!! }
        val aReceber = BigDecimal(total) - usado.values.sumOf { it }
        val centavo = BigDecimal("0.01")
        val (numero, sobra) = pix.map { it.docNum to it.saldo - (usado[it.docEntry] ?: BigDecimal.ZERO) }
            .filter { it.second > centavo }.minByOrNull { it.first } ?: return null
        if (aReceber <= centavo) return null
        fun reais(v: BigDecimal) = v.setScale(2).toString().replace('.', ',')
        val texto = "(7) Pedido com PIX pago: use o adiantamento $numero (saldo disponível R$ ${reais(sobra)}) até zerar a nota ou o adiantamento. " +
            "Valor ainda a receber: R$ ${reais(aReceber)}."
        return BatchRecusadoException("Pedido 999: 400 - $texto", BatchResponse(400, null, false, "-1", texto))
    }

    /** Envia a nota do pedido 8 abatendo [abatido], com a trava antiga e o [total] que o SAP calculou; devolve os abatimentos de cada envio. */
    private fun enviarComTravaAntiga(abatido: String, total: String, saldos: List<PixPagoDoPedido>): List<List<Pair<Int?, String>>> {
        val nota = notas[1].second
        nota.downPaymentsToDraw = CarregamentoService.abatimentosDoPix(saldos, BigDecimal(abatido))
        val pix = pixInicial + (8 to saldos)
        whenever(carregamentos.pixPagosPorPedido(pedidos)).thenReturn(pix)
        val envios = mutableListOf<List<Pair<Int?, String>>>()
        doAnswer {
            envios += abatimentos(nota)
            travaAntiga(nota, total, saldos)?.let { throw it }
            listOf(BatchResponse(201, null, true))
        }.whenever(batch).run(lote)
        enviar(pix)
        assertEquals(listOf("80.00", "50.00"), abatimentos(notas[0].second).map { it.second }, "a nota do outro pedido nao muda")
        return envios
    }

    @Test
    fun `trava antiga - total alguns centavos abaixo do SAP repete com o total certo`() {
        assertEquals(listOf(listOf(201 to "50.00"), listOf(201 to "50.03")),
            enviarComTravaAntiga("50.00", "50.03", listOf(pix(201, 6001, "70.00"))))
    }

    @Test
    fun `trava antiga - completa o primeiro PIX e passa para o seguinte`() {
        assertEquals(listOf(listOf(201 to "69.99"), listOf(201 to "70.00", 202 to "10.00")),
            enviarComTravaAntiga("69.99", "80.00", listOf(pix(201, 6001, "70.00"), pix(202, 6002, "30.00"))))
    }

    @Test
    fun `trava antiga - PIX menores que a nota sao usados inteiros e o resto fica a receber`() {
        assertEquals(listOf(listOf(201 to "60.00"), listOf(201 to "70.00", 202 to "30.00")),
            enviarComTravaAntiga("60.00", "150.00", listOf(pix(201, 6001, "70.00"), pix(202, 6002, "30.00"))))
    }

    @Test
    fun `trava antiga - o texto com acentos e reconhecido na resposta de verdade do lote`() {
        val texto = travaAntiga(notas[1].second, "50.03", pixInicial.getValue(8))!!.recusaAtomica!!.errorMessage
        val corpo = "--batchresponse_a\r\nContent-Type: application/http\r\n\r\nHTTP/1.1 400 Bad Request\r\nContent-ID: 2\r\n\r\n" +
            """{"error":{"code":"-1","message":{"lang":"pt-br","value":"$texto"}}}""" + "\r\n--batchresponse_a--"
        listOf("multipart/mixed;boundary=batchresponse_a", "multipart/mixed;boundary=batchresponse_a;charset=utf-8").forEach { tipo ->
            val rest = RestTemplate(JacksonMappers.restTemplateConverters())
            MockRestServiceServer.createServer(rest).expect(anything())
                .andRespond(withSuccess(corpo.toByteArray(), MediaType.parseMediaType(tipo)))
            val auth = mock<AuthService>()
            whenever(auth.executeWithValidSession<Any>(any(), any())).thenAnswer {
                @Suppress("UNCHECKED_CAST") (it.arguments[1] as (Session) -> Any).invoke(Session("s", "1", 30))
            }
            val servico = BatchService(rest, SapEnvrioment("http://sap.test", "user", "password", "companyDB"), mock(), auth)
            whenever(faturas.path()).thenReturn("/b1s/v1/Invoices")

            val recusa = assertThrows<BatchRecusadoException>(tipo) { servico.run(lote) }

            assertEquals(texto, recusa.recusaAtomica?.errorMessage, tipo)
            assertEquals(6001 to BigDecimal("0.03"), CarregamentoService.faltaReceberComPix(recusa.recusaAtomica!!.errorMessage!!), tipo)
        }
    }

    @Test
    fun `trava antiga - se os abatimentos nao mudariam a recusa volta sem repetir`() {
        val recusa = travaAntiga(notas[1].second, "60.00", listOf(pix(201, 6001, "70.00")))!!
        doAnswer { throw recusa }.whenever(batch).run(lote)
        whenever(carregamentos.pixPagosPorPedido(pedidos)).thenReturn(pixInicial + (8 to listOf(pix(201, 6001, "50.00"))))

        assertSame(recusa, assertThrows<BatchRecusadoException> { enviar() })
        verify(batch).run(lote)
    }

    @Test
    fun `a segunda recusa do mesmo pedido volta sem uma terceira tentativa`() {
        val segunda = recusa(5002, "95,00")
        val recusas = ArrayDeque(listOf(recusa(5001, "90,00"), segunda))
        whenever(carregamentos.pixPagosPorPedido(pedidos)).thenReturn(pixInicial)
        doAnswer { throw recusas.removeFirst() }.whenever(batch).run(lote)

        assertSame(segunda, assertThrows<BatchRecusadoException> { enviar() })
        verify(batch, times(2)).run(lote)
        verify(carregamentos).pixPagosPorPedido(pedidos)
    }

    @Test
    fun `perder a trava da ordem durante a retentativa impede o segundo envio`() {
        whenever(carregamentos.pixPagosPorPedido(pedidos)).thenReturn(pixInicial)
        doAnswer { throw recusa(5001, "90,00") }.whenever(batch).run(lote)
        var verificacoes = 0

        assertThrows<ContratoOcupadoException> {
            controller.enviarNotas(5, lote, notas, pixInicial) {
                if (++verificacoes == 2) throw ContratoOcupadoException("trava perdida")
            }
        }
        verify(batch).run(lote)
    }

    @Test
    fun `nao repete se o total e inatingivel com o saldo atualizado`() {
        val recusa = recusa(5002, "90,00")
        doAnswer { throw recusa }.whenever(batch).run(lote)
        whenever(carregamentos.pixPagosPorPedido(pedidos))
            .thenReturn(pixInicial + (7 to listOf(pix(101, 5001, "39.999"), pix(102, 5002, "50.00"))))

        assertSame(recusa, assertThrows<BatchRecusadoException> { enviar() })
        assertEquals(listOf(101 to "80.00", 102 to "50.00"), abatimentos(notas.first().second))
        verify(batch).run(lote)
    }

    @Test
    fun `total do SAP longe do esperado nao repete e diz os dois valores`() {
        //PIX de 130,00 para nota de 100,00: o SAP perdeu o desconto e pede o PIX inteiro. A repeticao gravaria a nota errada.
        val recusa = recusa(5001, "130,00")
        doAnswer { throw recusa }.whenever(batch).run(lote)
        whenever(carregamentos.pixPagosPorPedido(pedidos)).thenReturn(pixInicial)
        val erro = assertThrows<BatchRecusadoException> { controller.enviarNotas(5, lote, notas, pixInicial, mapOf(7 to BigDecimal("100.00"))) }
        assertEquals("Pedido 7: o SAP calculou outro total para a nota (R$ 130,00; o esperado era R$ 100,00). " +
            "Procure a Tecnologia e informe o número do pedido.", erro.message)
        assertSame(recusa.recusaAtomica, erro.recusaAtomica)
        verify(batch).run(lote)
    }

    @Test
    fun `diferenca de centavos continua repetindo com o total do SAP`() {
        doAnswer { throw recusa(5001, "99,96") }.doAnswer { emptyList<BatchResponse>() }.whenever(batch).run(lote)
        whenever(carregamentos.pixPagosPorPedido(pedidos)).thenReturn(pixInicial)
        controller.enviarNotas(5, lote, notas, pixInicial, mapOf(7 to BigDecimal("100.00")))
        assertEquals(listOf(101 to "80.00", 102 to "19.96"), abatimentos(notas.first().second))
    }

    @Test
    fun `PIX menor que a nota compara so ate o saldo`() {
        val nota = notas.first().second
        val pix = pixInicial.getValue(7)
        assertFalse(CarregamentoService.totalInesperado(BigDecimal("500.00"), BigDecimal("130.00"), pix, nota, limitadoAoPix = true))
        assertTrue(CarregamentoService.totalInesperado(BigDecimal("500.00"), BigDecimal("130.00"), pix, nota, limitadoAoPix = false))
    }

    @Test
    fun `recusa do lote diz que nada foi gerado`() {
        assertEquals("Pedido 9: 400 - (88) x. Nenhuma nota foi gerada, nem a dos outros pedidos desta ordem.",
            CarregamentoService.comNadaGerado("Pedido 9: 400 - (88) x", 3))
        assertEquals("Pedido 9: 400 - x. Nenhuma nota foi gerada.", CarregamentoService.comNadaGerado("Pedido 9: 400 - x.", 1))
        assertEquals("x. Nenhuma nota foi gerada: gere de novo.", CarregamentoService.comNadaGerado("x. Nenhuma nota foi gerada: gere de novo.", 3))
    }

    @Test
    fun `DocNum ambiguo na leitura atual nao permite corrigir a nota`() {
        val recusa = recusa(5002, "90,00")
        doAnswer { throw recusa }.whenever(batch).run(lote)
        whenever(carregamentos.pixPagosPorPedido(pedidos))
            .thenReturn(pixInicial + (8 to listOf(pix(201, 6001, "70.00"), pix(202, 5002, "25.00"))))

        assertSame(recusa, assertThrows<BatchRecusadoException> { enviar() })
        verify(batch).run(lote)
    }

    @Test
    fun `falha na consulta dos saldos mantem a recusa do SAP`() {
        val recusa = recusa(5002, "90,00")
        val falha = IllegalStateException("ODBC indisponivel")
        doAnswer { throw recusa }.whenever(batch).run(lote)
        whenever(carregamentos.pixPagosPorPedido(pedidos)).thenThrow(falha)

        assertSame(recusa, assertThrows<BatchRecusadoException> { enviar() })
        assertSame(falha, recusa.suppressed.single())
        verify(batch).run(lote)
    }

    @Test
    fun `timeout recusa sem rollback confirmado e outro erro do SAP nunca repetem`() {
        val pix = recusa(5002, "90,00")
        val falhas = listOf(
            ResourceAccessException(pix.message.orEmpty(), SocketTimeoutException("SAP")),
            BatchRecusadoException(pix.message.orEmpty()),
            BatchRecusadoException("400 - Lote insuficiente", BatchResponse(400, null, false, "-1", "Lote insuficiente")),
        )
        val respostas = ArrayDeque(falhas)
        doAnswer { throw respostas.removeFirst() }.whenever(batch).run(lote)

        falhas.forEach { falha -> assertSame(falha, assertThrows<Exception> { enviar() }) }
        verify(batch, times(falhas.size)).run(lote)
        verifyNoInteractions(carregamentos)
    }
}
