package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.comercial.devolucao.PreviaDivergenteException
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.comercial.operacao.OperacaoParcialException
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.security.liberacao.Solicitante
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal
import java.time.LocalDate

class EqualizacaoRetomadaTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val classificacao = mock<AdiantamentoContratoService>()
    private val adiantamentos = mock<DownPaymentService>()
    private val boletos = mock<StatusBoletoAdiantamentoService>()
    private val devolucao = mock<DevolucaoAdiantamentoService>()
    private val planos = mock<PlanosEqualizacaoService>()
    private val service = serviceCom(adiantamentos)

    private fun serviceCom(adiantamentos: DownPaymentService) = EqualizacaoTitulosVendaFuturaService(
        contratos, classificacao, adiantamentos, boletos, devolucao, planos,
        mock(), TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true))
    private val solicitante = Solicitante("7", "Admin")
    private val novos = listOf(NovoTituloEqualizacao("2099-01-01", BigDecimal("500.00")), NovoTituloEqualizacao("2099-02-01", BigDecimal("500.00")))
    private val plano = PlanoEqualizacaoGravado("equalizar:1:abc", BigDecimal("1000.00"), BigDecimal("0.00"), listOf(3, 4), novos)

    init {
        val c = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1).also { it.DocEntry = 1 }
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(LocalDate.parse("2026-01-10"))
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(c))))
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any())).thenReturn(novos.map { PaymentDueDates(it.valor, LocalDate.parse(it.vencimento)) })
        whenever(planos.gravar(eq(1), any(), any(), any(), any())).thenReturn(plano)
        whenever(devolucao.executarSobTrava(eq(1), any(), any(), any())).thenAnswer { listOf(DocumentoGerado("DEVOLUCAO", 100 + it.getArgument<Int>(1), null)) }
        whenever(adiantamentos.createAdiantamentosParcelas(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(listOf())
        titulos(3, 4)
    }

    private fun linha(entry: Int, total: String = "300") =
        AdiantamentoContrato(entry, entry, "2099-01-01", BigDecimal(total), "N", "O", BigDecimal.ZERO, BigDecimal.ZERO, 0)

    private fun titulos(vararg entries: Int) = whenever(classificacao.classificar(1)).thenReturn(entries.map { linha(it) })

    private fun emitidas(): List<LocalDate> {
        val parcelas = argumentCaptor<List<PaymentDueDates>>()
        verify(adiantamentos).createAdiantamentosParcelas(any(), parcelas.capture(), any(), any(), any(), eq("equalizar:1:abc"), any(), any())
        return parcelas.firstValue.map { it.dueDate }
    }

    @Test
    fun `plano e gravado antes da primeira devolucao e tudo sai na mesma operacao`() {
        val previa = service.previa(1)
        assertFalse(previa.retomada)
        assertEquals(listOf("2099-01-01", "2099-02-01"), previa.novos.map { it.vencimento })
        service.executar(1, solicitante, previa.assinatura)
        inOrder(planos, devolucao, adiantamentos) {
            verify(devolucao).conferir(1, 4)
            verify(planos).gravar(eq(1), any(), any(), eq(listOf(3, 4)), eq(novos))
            verify(devolucao).executarSobTrava(eq(1), eq(3), any(), any())
            verify(devolucao).executarSobTrava(eq(1), eq(4), any(), any())
            verify(adiantamentos).createAdiantamentosParcelas(any(), any(), any(), any(), any(), eq("equalizar:1:abc"), any(), any())
        }
    }

    /** A primeira equalizacao tira do contrato os titulos que devolve: a segunda so ve os de ontem. */
    @Test
    fun `equalizar de novo nao recomeca o prazo da condicao`() {
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(LocalDate.parse("2026-01-20"))
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any())).thenAnswer {
            listOf(PaymentDueDates(it.getArgument<BigDecimal>(1), it.getArgument<LocalDate>(2).plusDays(121))) }
        val hoje = LocalDate.parse("2026-03-01")
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(3, "1000").copy(DocDate = "2026-01-20")))
        val primeira = service.previa(1, hoje)
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(8, "1000").copy(DocDate = "2026-03-01")))
        val segunda = service.previa(1, hoje.plusDays(4))
        assertEquals(listOf("2026-05-21"), primeira.novos.map { it.vencimento })
        assertEquals(primeira.novos.map { it.vencimento }, segunda.novos.map { it.vencimento })
    }

    /** Contrato de 1000: 500 entregues e apropriados, 500 em aberto; a devolucao de 150 da entrega virou credito. */
    @Test
    fun `credito de devolucao nao diminui o que se cobra nem e devolvido`() {
        val usado = AdiantamentoContrato(5, 5, "2099-01-01", BigDecimal("500"), "N", "C", BigDecimal("500"), BigDecimal("500"), 0)
        val credito = AdiantamentoContrato(6, 6, "2099-01-01", BigDecimal("150"), "N", "C", BigDecimal.ZERO, BigDecimal.ZERO, 0, CreditoDevolucao = 1)
        whenever(classificacao.classificar(1)).thenReturn(listOf(usado, credito, linha(7, "500")))
        val previa = service.previa(1)
        assertEquals(listOf(7), previa.cancelar.map { it.docEntry })
        assertEquals(listOf(5), previa.mantidos.map { it.docEntry })
        assertEquals(0, previa.novos.sumOf { it.valor }.compareTo(BigDecimal("500")))
    }

    @Test
    fun `PIX valido aparece na previa como aviso e a equalizacao comeca`() {
        whenever(classificacao.avisosDoPix(1, listOf(3, 4))).thenReturn(listOf("PIX válido até"))
        val previa = service.previa(1)
        assertEquals(emptyList<String>() to listOf("PIX válido até"), previa.bloqueios to previa.avisos)
        service.executar(1, solicitante)
        verify(planos).gravar(any(), any(), any(), any(), any())
    }

    @Test
    fun `sem o plano gravado nada e devolvido`() {
        whenever(planos.gravar(any(), any(), any(), any(), any())).thenThrow(RuntimeException("SL fora"))
        assertEquals("NADA_GRAVADO", assertThrows<OperacaoNaoGravadaException> { service.executar(1, solicitante) }.codigo)
        verify(devolucao, never()).executarSobTrava(any(), any(), any(), any())
    }

    @Test
    fun `recusa do SAP depois da primeira devolucao nao diz que nada foi gravado`() {
        whenever(devolucao.executarSobTrava(eq(1), eq(4), any(), any())).thenAnswer { throw BatchRecusadoException("periodo fechado") }
        assertEquals("GRAVADO_PARCIAL", assertThrows<OperacaoParcialException> { service.executar(1, solicitante) }.codigo)
    }

    @Test
    fun `retomada devolve so o que falta e reenvia a parcela com o numero dela`() {
        whenever(planos.ultimo(1)).thenReturn(plano)
        whenever(planos.emitidos(plano)).thenReturn(mapOf(1 to 8))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(4), linha(8, "500")))
        val previa = service.previa(1)
        assertTrue(previa.retomada)
        assertEquals(listOf(4), previa.cancelar.map { it.docEntry })
        assertEquals(listOf("2099-02-01"), previa.novos.map { it.vencimento })
        service.executar(1, solicitante, previa.assinatura)
        verify(planos, never()).gravar(any(), any(), any(), any(), any())
        verify(devolucao, never()).executarSobTrava(eq(1), eq(8), any(), any())
        // o plano inteiro vai com a mesma marca: a parcela 1 e achada pela marca, nao emitida de novo
        assertEquals(novos.map { LocalDate.parse(it.vencimento) }, emitidas())
    }

    private fun condicao(vararg datas: String) = whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any()))
        .thenReturn(datas.map { PaymentDueDates(BigDecimal("1000").divide(BigDecimal(datas.size)), LocalDate.parse(it)) })

    @Test
    fun `titulo novo nasce no vencimento original e a previa avisa quais ja estao vencidos`() {
        val hoje = LocalDate.parse("2026-12-30")
        condicao("2026-11-10")
        val aVista = service.previa(1, hoje)
        assertEquals(listOf("2026-11-10"), aVista.novos.map { it.vencimento })
        assertEquals(listOf("1 título novo já nasce vencido (10/11/2026).", aumento("1.000,00")), aVista.avisos)
        whenever(classificacao.avisosDoPix(1, listOf(3, 4))).thenReturn(listOf("PIX válido até"))
        condicao("2026-11-10", "2026-12-10", "2026-12-30", "2027-01-10")
        assertEquals(listOf("PIX válido até", "2 títulos novos já nascem vencidos (10/11/2026 e 10/12/2026).", aumento("500,00")),
            service.previa(1, hoje).avisos)
    }

    /** Titulo da regra anterior: a parcela de novembro tinha ido para a de dezembro. O contrato ja fecha; nada pode nascer vencido. */
    @Test
    fun `titulo que juntou duas parcelas nao faz nascer uma vencida, pago todo ou em parte`() {
        whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any())).thenReturn(listOf("300" to "2026-11-10", "300" to "2026-12-10", "400" to "2027-01-10")
            .map { (valor, data) -> PaymentDueDates(BigDecimal(valor), LocalDate.parse(data)) })
        for (pago in listOf("600", "150")) {
            whenever(classificacao.classificar(1)).thenReturn(listOf(
                linha(3, "600").copy(DocDueDate = "2026-12-10", Pago = BigDecimal(pago)), linha(4, "400").copy(DocDueDate = "2027-01-10")))
            val previa = service.previa(1, LocalDate.parse("2026-12-30"))
            assertEquals(listOf(4), previa.cancelar.map { it.docEntry })
            assertEquals(listOf("2027-01-10" to BigDecimal("400")), previa.novos.map { it.vencimento to it.valor })
            assertEquals(emptyList<String>(), previa.avisos)
        }
    }

    private fun aumento(valor: String) =
        "Esta equalização aumenta em R$ $valor o valor vencido deste cliente. Confira com o financeiro antes de confirmar."

    private fun parcelas(vararg p: Pair<String, String>) = whenever(adiantamentos.vencimentosPelaCondicao(any(), any(), any()))
        .thenReturn(p.map { (data, valor) -> PaymentDueDates(BigDecimal(valor), LocalDate.parse(data)) })

    private fun titulo(entry: Int, vencimento: String, valor: String, pago: String = "0") =
        linha(entry, valor).copy(DocDueDate = vencimento, Pago = BigDecimal(pago))

    private fun previaCom(vararg titulos: AdiantamentoContrato): PreviaEqualizacao {
        whenever(classificacao.classificar(1)).thenReturn(titulos.toList())
        return service.previa(1, LocalDate.parse("2026-12-30"))
    }

    private fun PreviaEqualizacao.avisoDeAumento() = avisos.singleOrNull { "aumenta" in it }

    /** A segunda parcela paga e a primeira sem titulo: o "Gerar adiantamentos" manda equalizar, entao aqui nao pode recusar. */
    @Test
    fun `depois do Devolver a equalizacao emite a parcela vencida, com aviso`() {
        parcelas("2026-11-10" to "500", "2027-01-10" to "500")
        val antes = previaCom(titulo(3, "2026-11-10", "500"), titulo(4, "2027-01-10", "500", "500"))
        assertEquals(emptyList<String>() to null, antes.bloqueios to antes.avisoDeAumento())
        val depois = previaCom(titulo(4, "2027-01-10", "500", "500"))
        assertEquals(emptyList<String>() to listOf("2026-11-10"), depois.bloqueios to depois.novos.map { it.vencimento })
        assertEquals(aumento("500,00"), depois.avisoDeAumento())
        // na execucao vale o dia de hoje
        parcelas("2020-11-10" to "500", "2099-01-10" to "500")
        whenever(classificacao.classificar(1)).thenReturn(listOf(titulo(4, "2099-01-10", "500", "500")))
        whenever(planos.gravar(eq(1), any(), any(), any(), any())).thenAnswer { plano.copy(novos = it.getArgument(4)) }
        service.executar(1, solicitante, service.previa(1).assinatura)
        assertEquals(listOf(LocalDate.parse("2020-11-10")), emitidas())
    }

    @Test
    fun `plano interrompido que o contrato novo descartou nao deixa a equalizacao sem saida`() {
        parcelas("2020-11-10" to "500", "2099-01-10" to "500")
        val interrompido = plano.copy(total = BigDecimal("900.00"), mantido = BigDecimal("500.00"), devolver = listOf(3),
            novos = listOf(NovoTituloEqualizacao("2020-11-10", BigDecimal("400.00"))))
        whenever(planos.ultimo(1)).thenReturn(interrompido)
        whenever(classificacao.classificar(1)).thenReturn(listOf(titulo(4, "2099-01-10", "500", "500")))
        val previa = service.previa(1)
        assertFalse(previa.retomada)
        assertEquals(emptyList<String>() to aumento("500,00"), previa.bloqueios to previa.avisoDeAumento())
        whenever(planos.gravar(eq(1), any(), any(), any(), any())).thenAnswer { plano.copy(novos = it.getArgument(4)) }
        service.executar(1, solicitante, previa.assinatura)
        assertEquals(listOf(LocalDate.parse("2020-11-10")), emitidas())
    }

    @Test
    fun `aviso de aumento usa so valores, para quem esta em dia ou ja atrasado`() {
        // vencimento renovado para 31/12: conta para a parcela de janeiro e a de novembro sai de novo
        parcelas("2026-11-10" to "500", "2027-01-10" to "500")
        assertEquals(aumento("500,00"), previaCom(titulo(3, "2026-12-31", "500", "100"), titulo(4, "2027-01-10", "500")).avisoDeAumento())
        // total do contrato subiu de 2.000 para 2.100
        parcelas("2026-11-10" to "1050", "2027-01-10" to "1050")
        val maior = previaCom(titulo(3, "2026-12-31", "1000", "100"), titulo(4, "2027-01-10", "1100"))
        assertEquals(listOf("2026-11-10" to 1050, "2026-12-31" to 50), maior.novos.map { it.vencimento to it.valor.toInt() })
        assertEquals(emptyList<String>() to aumento("1.050,00"), maior.bloqueios to maior.avisoDeAumento())
        // ja atrasado: so a diferenca conta
        assertEquals(aumento("350,00"), previaCom(titulo(3, "2026-12-20", "700"), titulo(4, "2027-01-10", "1050", "1050")).avisoDeAumento())
    }

    /** O titulo devolvido vence depois do novo, mas ja estava vencido: a divida e a mesma. */
    @Test
    fun `a mesma divida que so muda de data nao e aumento`() {
        parcelas("2026-12-04" to "500", "2027-01-04" to "500")
        val previa = previaCom(titulo(3, "2026-12-20", "500"), titulo(4, "2027-01-04", "500", "100"))
        assertEquals(listOf("2026-12-04"), previa.novos.map { it.vencimento })
        assertEquals(emptyList<String>() to listOf("1 título novo já nasce vencido (04/12/2026)."), previa.bloqueios to previa.avisos)
    }

    @Test
    fun `aumento de ate dez centavos nao avisa, e titulo que vence hoje nao conta como vencido`() {
        parcelas("2026-12-04" to "500", "2027-01-04" to "500")
        val pago = titulo(4, "2027-01-04", "500", "500")
        assertEquals(null, previaCom(titulo(3, "2026-12-04", "499.90"), pago).avisoDeAumento())
        assertEquals(aumento("0,11"), previaCom(titulo(3, "2026-12-04", "499.89"), pago).avisoDeAumento())
        assertEquals(aumento("500,00"), previaCom(titulo(3, "2026-12-30", "500"), pago).avisoDeAumento())
        parcelas("2026-12-30" to "500", "2027-01-04" to "500")
        assertEquals(emptyList<String>(), previaCom(pago).avisos)
    }

    @Test
    fun `titulos a vencer nao geram aviso de vencido`() {
        assertEquals(emptyList<String>(), service.previa(1).avisos)
    }

    @Test
    fun `retomada mantem as datas gravadas mesmo com parcela vencida`() {
        val vencidos = listOf(NovoTituloEqualizacao("2020-11-10", BigDecimal("500.00")), NovoTituloEqualizacao("2020-12-10", BigDecimal("500.00")))
        val gravado = plano.copy(novos = vencidos)
        whenever(planos.ultimo(1)).thenReturn(gravado)
        whenever(planos.emitidos(gravado)).thenReturn(mapOf(1 to 8))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(4), linha(8, "500")))
        val previa = service.previa(1)
        assertTrue(previa.retomada)
        assertEquals(listOf("2020-12-10"), previa.novos.map { it.vencimento })
        assertEquals(listOf("1 título novo já nasce vencido (10/12/2020).", aumento("500,00")), previa.avisos)
        service.executar(1, solicitante, previa.assinatura)
        verify(planos, never()).gravar(any(), any(), any(), any(), any())
        verify(devolucao, never()).executarSobTrava(eq(1), eq(8), any(), any())
        assertEquals(vencidos.map { LocalDate.parse(it.vencimento) }, emitidas())
    }

    /** Regra anterior: a parcela vencida ia para "amanha" ou para a seguinte, e o plano gravado guardou essas datas. */
    @Test
    fun `plano gravado pela regra anterior termina com as parcelas dele, sem recalcular pela condicao`() {
        condicao("2020-11-10")
        val antigo = plano.copy(novos = listOf(NovoTituloEqualizacao("2020-12-31", BigDecimal("600.00")), NovoTituloEqualizacao("2021-01-30", BigDecimal("400.00"))))
        whenever(planos.ultimo(1)).thenReturn(antigo)
        whenever(planos.emitidos(antigo)).thenReturn(mapOf(1 to 8))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(8, "600")))
        val previa = service.previa(1)
        assertTrue(previa.retomada)
        assertEquals(emptyList<Int>(), previa.cancelar.map { it.docEntry })
        assertEquals(listOf("2021-01-30" to BigDecimal("400.00")), previa.novos.map { it.vencimento to it.valor })
        service.executar(1, solicitante, previa.assinatura)
        assertEquals(listOf("2020-12-31", "2021-01-30").map(LocalDate::parse), emitidas())
    }

    @Test
    fun `titulo do plano devolvido no SAP faz valer uma previa nova e a parcela dele nao se perde`() {
        whenever(planos.ultimo(1)).thenReturn(plano)
        whenever(planos.emitidos(plano)).thenReturn(mapOf(1 to 8))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(4), linha(8, "500").copy(Devolvido = 1)))
        val previa = service.previa(1)
        assertFalse(previa.retomada)
        assertEquals(listOf(4), previa.cancelar.map { it.docEntry })
        assertEquals(0, previa.novos.sumOf { it.valor }.compareTo(BigDecimal("1000")))
    }

    @Test
    fun `plano terminado ou que nao cabe mais no contrato vira previa nova`() {
        whenever(planos.ultimo(1)).thenReturn(plano)
        whenever(planos.emitidos(plano)).thenReturn(mapOf(1 to 8, 2 to 9))
        titulos(8, 9)
        assertFalse(service.previa(1).retomada)
        // titulo novo, fora do plano: o mantido mudou
        whenever(planos.emitidos(plano)).thenReturn(mapOf(1 to 8))
        titulos(4, 8, 12)
        assertFalse(service.previa(1).retomada)
    }

    @Test
    fun `contrato que mudou desde a previa recusa sem gravar`() {
        val assinatura = service.previa(1).assinatura
        titulos(3, 4, 5)
        assertThrows<PreviaDivergenteException> { service.executar(1, solicitante, assinatura) }
        verify(planos, never()).gravar(any(), any(), any(), any(), any())
    }

    @Test
    fun `adiantamento sem boleto aparece no resultado`() {
        whenever(adiantamentos.boletoAutomatico).thenReturn(true)
        whenever(adiantamentos.createAdiantamentosParcelas(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer {
            val doc = Document("C1", "2099-01-01", listOf(), "1").also { d -> d.docEntry = 8; d.docNum = "80" }
            it.getArgument<(Document) -> Unit>(2)(doc)
            it.getArgument<(Document) -> Unit>(4)(doc)
            listOf<String>()
        }
        assertEquals("ADIANTAMENTO_SEM_BOLETO", service.executar(1, solicitante).single { it.docEntry == 8 }.tipo)
    }

    /** A data do documento e a do SAP (hoje): so o vencimento vai no passado. Mandar DocDate/TaxDate mudaria a contabilidade. */
    @Test
    fun `adiantamento vencido vai para o SAP so com o vencimento no passado`() {
        val pedidos = mock<OrdersService>()
        val real = spy(DownPaymentService(mock(), mock(), pedidos, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(),
            "VF-ITEM", 79, "none", mock(), mock()))
        fun odata(json: String) = OData(linkedMapOf("value" to json))
        whenever(pedidos.getById(10)).thenReturn(odata(OData().mapper.writeValueAsString(OrderSales("C1", "2099-01-01", listOf()))))
        doReturn(listOf(PaymentDueDates(BigDecimal("1000"), LocalDate.parse("2020-11-10")))).whenever(real).vencimentosPelaCondicao(any(), any(), any())
        doReturn(odata("[]")).whenever(real).get(any<Filter>())
        doReturn(odata("""{"DocEntry":9,"DocNum":"90","CardCode":"C1","DocDueDate":"2020-11-10","DocumentLines":[],"BPL_IDAssignedToInvoice":"1"}"""))
            .whenever(real).save(any())
        whenever(planos.gravar(eq(1), any(), any(), any(), any())).thenAnswer { plano.copy(novos = it.getArgument(4)) }

        serviceCom(real).executar(1, solicitante)

        val salvo = argumentCaptor<Document>()
        verify(real).save(salvo.capture())
        val json = OData().mapper.readTree(OData().mapper.writeValueAsString(salvo.firstValue))
        assertEquals("2020-11-10", json.get("DocDueDate").asText())
        listOf("DocDate", "TaxDate", "DocumentInstallments", "U_vencimento_original").forEach { assertFalse(json.has(it), it) }
    }

    @Test
    fun `retomada com boleto automatico desligado retorna titulos novos e existentes sem pendencia`() {
        val banco = mock<BankPlusService>()
        val pedidos = mock<OrdersService>()
        val real = spy(DownPaymentService(mock(), mock(), pedidos, mock(), banco, mock(), mock(), mock(), mock(), mock(), mock(),
            "VF-ITEM", 79, "none", mock(), mock()))
        fun odata(json: String) = OData(linkedMapOf("value" to json))
        val pedido = OrderSales("C1", "2099-01-01", listOf())
        whenever(pedidos.getById(10)).thenReturn(odata(OData().mapper.writeValueAsString(pedido)))
        doReturn(odata("""[{"DocEntry":8,"DocNum":"80","CardCode":"C1","DocDueDate":"2099-01-01","DocumentLines":[],"BPL_IDAssignedToInvoice":"1"}]"""),
            odata("[]")).whenever(real).get(any<Filter>())
        doReturn(odata("""{"DocEntry":9,"DocNum":"90","CardCode":"C1","DocDueDate":"2099-02-01","DocumentLines":[],"BPL_IDAssignedToInvoice":"1"}"""))
            .whenever(real).save(any())
        whenever(planos.ultimo(1)).thenReturn(plano)
        whenever(planos.emitidos(plano)).thenReturn(mapOf(1 to 8))
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(4), linha(8, "500")))

        val service = serviceCom(real)
        val previa = service.previa(1)
        assertTrue(previa.retomada)
        assertTrue(previa.avisos.isEmpty())
        assertEquals(listOf(DocumentoGerado("DEVOLUCAO", 104, null), DocumentoGerado("ADIANTAMENTO", 8, 80),
            DocumentoGerado("ADIANTAMENTO", 9, 90)), service.executar(1, solicitante, previa.assinatura))
        verify(real).save(any())
        verify(devolucao).conferir(1, 4)
        verifyNoInteractions(banco, boletos)
    }
}
