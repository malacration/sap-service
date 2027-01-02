package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.rastreio.CarimboPortal
import java.math.BigDecimal
import java.time.LocalDate

class EmissaoAdiantamentoVendaFuturaServiceTest {
    private val INICIO = LocalDate.parse("2026-02-01")

    private fun linha(entry: Int, total: String, pago: String, devolvido: Int = 0, cancelado: String = "N") =
        AdiantamentoContrato(entry, entry, "2099-01-01", BigDecimal(total), cancelado, "O",
            BigDecimal(pago), BigDecimal.ZERO, devolvido)

    /** Adiantamento cancelado (troca ou devolucao desfez um titulo): o saldo que sobra e legitimo. */
    private fun cancelado() = linha(9, "200", "0", cancelado = "Y")

    private fun servico(contrato: Contrato, lista: List<AdiantamentoContrato>, downPayments: DownPaymentService = mock()):
        EmissaoAdiantamentoVendaFuturaService {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(INICIO)
        whenever(classificacao.classificar(1)).thenReturn(lista)
        return EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments,
            TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true))
    }

    private fun contrato() = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
        .also { it.DocEntry = 1 }

    @Test fun `residual ate dez centavos nao emite boleto`() {
        for (residual in listOf("0.01", "0.05", "0.10")) {
            val pagamentos = mock<DownPaymentService>()
            val totalAdiantado = BigDecimal("1000.00") - BigDecimal(residual)
            val service = servico(contrato(), listOf(linha(1, totalAdiantado.toPlainString(), "0")), pagamentos)
            assert("absorvido" in service.previa(1).bloqueio!!)
            assertEquals("NADA_GRAVADO", assertThrows<br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException> { service.emitir(1) }.codigo)
            verify(pagamentos, never()).createAdiantamentoBycontrato(any(), any(), org.mockito.kotlin.anyOrNull(), any(), org.mockito.kotlin.anyOrNull(), any())
        }
    }

    @Test
    fun `previa informa adiantamento aberto sem boleto`() {
        val status = mock<StatusBoletoAdiantamentoService>()
        whenever(status.consultar(1, 1)).thenReturn(emptyList())
        val pagamentos = mock<DownPaymentService> { on { boletoAutomatico }.thenReturn(true) }
        val service = servico(contrato(), listOf(linha(1, "300", "0")), pagamentos).also { it.boletos = status }
        val previa = service.previa(1)
        org.junit.jupiter.api.Assertions.assertTrue(previa.avisos.single().contains("DocEntry 1"))
    }

    @Test
    fun `credito de devolucao nao reduz o saldo a emitir nem conta como parcela`() {
        val credito = linha(5, "150", "0").copy(DocStatus = "C", CreditoDevolucao = 1)
        assertEquals(0, previaEmissao(BigDecimal("1000"), listOf(linha(1, "400", "400"), credito)).saldo.compareTo(BigDecimal("600")))
        val service = servico(contrato(), emptyList())
        assertEquals(null, service.bloqueioEmissaoIncompleta(contrato(), listOf(credito)))
        assertEquals(null, service.parcelasQueFaltam(contrato(), listOf(credito), BigDecimal("1000")))
    }

    @Test
    fun `saldo confirmado divergente impede emissao`() {
        val downPayments = mock<DownPaymentService>()
        val service = servico(contrato(), emptyList(), downPayments)
        assertThrows<IllegalStateException> { service.emitir(1, BigDecimal("999.99")) }
        verify(downPayments, never()).createAdiantamentoBycontrato(any(), any(), org.mockito.kotlin.anyOrNull(), any(), org.mockito.kotlin.anyOrNull(), any())
    }

    @Test
    fun `emissao recusada nao reabre contrato com saldo a entregar`() {
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            mapOf("Item" to "A", "Contratado" to "1", "Entregue" to "0", "Reservado" to "0"))))
        val status = mock<StatusContratoVendaFuturaService>()
        val saldo = SaldoContratoVendaFuturaService(odbc, status, mock())
        val concluido = contrato().also { it.U_status = Status.concluido }
        val pagamentos = mock<DownPaymentService>()

        fun recusar(lista: List<AdiantamentoContrato>, mensagem: String, confirmado: BigDecimal? = null) {
            val service = servico(concluido, lista, pagamentos).also { it.saldo = saldo }
            val erro = assertThrows<OperacaoNaoGravadaException> { service.emitir(1, confirmado) }
            org.junit.jupiter.api.Assertions.assertTrue(erro.message!!.contains(mensagem), erro.message)
        }

        recusar(emptyList(), "saldo do contrato mudou", BigDecimal("999.99"))
        recusar(listOf(linha(1, "1000", "0")), "não possui saldo")
        recusar(listOf(linha(1, "333.33", "0")), "Equalizar títulos")
        verify(status, never()).atualizar(any(), any(), any(), anyOrNull(), anyOrNull())
        verify(pagamentos, never()).createAdiantamentoBycontrato(any(), any(), anyOrNull(), any(), anyOrNull(), any())
        verify(pagamentos, never()).createAdiantamentosParcelas(any(), any(), any(), any(), any(), anyOrNull(), any(), any())
    }

    @Test
    fun `emissao aceita com duas parcelas reabre o contrato uma vez, antes da primeira`() {
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            mapOf("Item" to "A", "Contratado" to "1", "Entregue" to "0", "Reservado" to "0"))))
        val gravacoes = mutableListOf<String>()
        val status = mock<StatusContratoVendaFuturaService>()
        whenever(status.atualizar(any(), any(), any(), anyOrNull(), anyOrNull())).thenAnswer { gravacoes += "status ${it.getArgument<Status>(1)}"; Unit }
        val pedidos = mock<br.andrew.sap.services.documents.OrdersService>()
        whenever(pedidos.getById(10)).thenReturn(OData(linkedMapOf("value" to
            OData().mapper.writeValueAsString(br.andrew.sap.model.sap.documents.OrderSales("C1", "2099-01-01", listOf())))))
        val condicoes = mock<br.andrew.sap.services.bank.PaymentTermsTypesService>()
        whenever(condicoes.getParcelas(13)).thenReturn(listOf(30, 60).map { dias ->
            OData().mapper.readValue("""{"InstDays":$dias,"InstMonth":0,"InstPrcnt":"50"}""", br.andrew.sap.model.payment.PaymentTermsLines::class.java) })
        val real = org.mockito.kotlin.spy(DownPaymentService(mock(), mock(), pedidos, condicoes, mock(), mock(), mock(), mock(), mock(),
            mock(), mock(), "VF-ITEM", 79, "none", mock(), mock()))
        org.mockito.kotlin.doAnswer {
            val p = it.getArgument<br.andrew.sap.model.payment.PaymentDueDates>(1)
            gravacoes += "parcela ${p.value.toInt()}"
            br.andrew.sap.model.sap.documents.base.Document("C1", p.dueDate.toString(), listOf(), "1").also { d -> d.docEntry = gravacoes.size }
        }.whenever(real).adiantamentosVendaFuturaSave(any(), any(), anyOrNull())

        servico(contrato().also { it.U_status = Status.concluido; it.U_condicaoPagamento = 13 }, emptyList(), real)
            .also { it.saldo = SaldoContratoVendaFuturaService(odbc, status, mock()) }.emitir(1)

        assertEquals(listOf("status aberto", "parcela 500", "parcela 500"), gravacoes)
    }

    @Test
    fun `emissao interrompida no meio das parcelas nao junta o resto no primeiro vencimento`() {
        val downPayments = mock<DownPaymentService>()
        val erro = assertThrows<IllegalStateException> { servico(contrato(), listOf(linha(1, "333.33", "0")), downPayments).emitir(1) }
        assert("administrador" in erro.message!! && "Equalizar títulos" in erro.message!!)
        verify(downPayments, never()).createAdiantamentoBycontrato(any(), any(), org.mockito.kotlin.anyOrNull(), any(), org.mockito.kotlin.anyOrNull(), any())
    }

    @Test
    fun `emissao incompleta depois de equalizar nao agrupa parcelas futuras`() {
        val downPayments = mock<DownPaymentService>()
        whenever(downPayments.vencimentosPelaCondicao(any(), any(), any())).thenReturn(listOf(
            br.andrew.sap.model.payment.PaymentDueDates(BigDecimal("500"), LocalDate.parse("2099-01-01")),
            br.andrew.sap.model.payment.PaymentDueDates(BigDecimal("500"), LocalDate.parse("2099-02-01"))))
        val service = servico(contrato(), listOf(linha(1, "500", "0").copy(DocDueDate = "2099-01-01"), cancelado()), downPayments)
        assert("administrador" in service.previa(1).bloqueio!!)
        verify(downPayments).vencimentosPelaCondicao(any(), any(), eq(INICIO))
        val erro = assertThrows<IllegalStateException> { service.emitir(1) }
        assert("administrador" in erro.message!!)
        verify(downPayments, never()).createAdiantamentoBycontrato(any(), any(), org.mockito.kotlin.anyOrNull(), any(), org.mockito.kotlin.anyOrNull(), any())
    }

    /** A falta da parcela vencida passa para a seguinte, que so um devolvido pago cobria. A equalizacao tem outra regra e nao pode mudar esta. */
    @Test
    fun `falta de parcela vencida ainda conta na seguinte ao conferir a emissao incompleta`() {
        val downPayments = mock<DownPaymentService>()
        whenever(downPayments.vencimentosPelaCondicao(any(), any(), any())).thenReturn(listOf(parcela("600", "2020-01-10"), parcela("400", "2099-01-10")))
        val service = servico(contrato(), listOf(linha(1, "300", "0").copy(DocDueDate = "2020-01-10"),
            linha(2, "400", "400", devolvido = 1).copy(DocDueDate = "2099-01-10")), downPayments)
        assert("administrador" in service.previa(1).bloqueio!!)
        assertThrows<IllegalStateException> { service.emitir(1) }
    }

    @Test
    fun `contrato cancelado nao gera adiantamento`() {
        val downPayments = mock<DownPaymentService>()
        val cancelado = contrato().also { it.U_status = br.andrew.sap.model.self.vendafutura.Status.cancelado }
        val service = servico(cancelado, listOf(linha(1, "300", "100", devolvido = 1)), downPayments)
        assert("cancelado" in service.previa(1).bloqueio!!)
        assertEquals("NADA_GRAVADO", assertThrows<br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException> { service.emitir(1) }.codigo)
        verify(downPayments, never()).createAdiantamentoBycontrato(any(), any(), org.mockito.kotlin.anyOrNull(), any(), org.mockito.kotlin.anyOrNull(), any())
    }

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
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments, TravaContratoVendaFutura(redis, true))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(INICIO)
        whenever(classificacao.classificar(1)).thenReturn(listOf(
            linha(2, "300", "100", devolvido = 1).copy(DocDueDate = "2099-02-01"),
            linha(1, "400", "0").copy(DocDueDate = "2099-01-01")))

        whenever(downPayments.vencimentosPelaCondicao(any(), any(), any())).thenReturn(listOf(
            br.andrew.sap.model.payment.PaymentDueDates(BigDecimal("1000"), LocalDate.parse("2099-01-01"))))
        service.emitir(1)

        verify(downPayments).createAdiantamentoBycontrato(any(), eq(BigDecimal("500.00")), eq(LocalDate.parse("2099-01-01")), any(), org.mockito.kotlin.anyOrNull(), any())
    }

    @Test
    fun `nao emite saldo menor ou igual a um centavo`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments, TravaContratoVendaFutura(redis, true))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(INICIO)
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(1, "999.99", "0")))

        assertEquals("NADA_GRAVADO", assertThrows<br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException> { service.emitir(1) }.codigo)
        verify(downPayments, never()).createAdiantamentoBycontrato(any(), any(), any(), any(), org.mockito.kotlin.anyOrNull(), any())
    }

    @Test
    fun `sem adiantamento valido usa condicao a partir de hoje`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments, TravaContratoVendaFutura(redis, true))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(INICIO)
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(1, "300", "100", devolvido = 1)))

        service.emitir(1)

        verify(downPayments).createAdiantamentoBycontrato(any(), eq(BigDecimal("900.00")), isNull(), any(), org.mockito.kotlin.anyOrNull(), any())
    }

    @Test
    fun `vencimento yyyyMMdd das SQLQueries e aceito na emissao e na previa`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments, TravaContratoVendaFutura(redis, true))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(INICIO)
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(1, "400", "0").copy(DocDueDate = "20990315"), cancelado()))

        whenever(downPayments.vencimentosPelaCondicao(any(), any(), any())).thenReturn(listOf(
            br.andrew.sap.model.payment.PaymentDueDates(BigDecimal("1000"), LocalDate.parse("2099-03-15"))))
        service.emitir(1)
        verify(downPayments).createAdiantamentoBycontrato(any(), eq(BigDecimal("600.00")), eq(LocalDate.parse("2099-03-15")), any(), org.mockito.kotlin.anyOrNull(), any())
        assertEquals("2099-03-15", service.previa(1).adiantamentos.first().vencimento)
    }

    @Test
    fun `dataSap aceita os dois formatos`() {
        assertEquals(LocalDate.parse("2099-03-15"), dataSap("20990315"))
        assertEquals(LocalDate.parse("2099-03-15"), dataSap("2099-03-15T00:00:00"))
        assertEquals(LocalDate.parse("2099-03-15"), dataSap(" 2099-03-15 "))
    }

    @Test
    fun `vencimento do ultimo valido no passado vira condicao a partir de hoje`() {
        val hoje = LocalDate.parse("2026-12-16")
        assertEquals(null, vencimentoSaldo(LocalDate.parse("2026-10-01"), hoje))
        assertEquals(hoje.plusDays(1), vencimentoSaldo(hoje, hoje))
        assertEquals(LocalDate.parse("2027-01-10"), vencimentoSaldo(LocalDate.parse("2027-01-10"), hoje))
        assertEquals(null, vencimentoSaldo(null, hoje))
    }

    @Test
    fun `ultimo valido vencido emite pela condicao e devolve o aviso do BankPlus`() {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService> { on { boletoAutomatico }.thenReturn(true) }
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments,
            TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true))
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(INICIO)
        whenever(classificacao.classificar(1)).thenReturn(listOf(linha(1, "400", "0").copy(DocDueDate = "2026-10-01"), cancelado()))
        whenever(downPayments.createAdiantamentoBycontrato(any(), eq(BigDecimal("600.00")), isNull(), any(), org.mockito.kotlin.anyOrNull(), any()))
            .thenReturn(listOf("boleto nao registrado"))

        whenever(downPayments.vencimentosPelaCondicao(any(), any(), any())).thenReturn(listOf(
            br.andrew.sap.model.payment.PaymentDueDates(BigDecimal("1000"), LocalDate.parse("2026-10-01"))))
        assertEquals(listOf("boleto nao registrado"), service.emitir(1).avisos)
    }

    private fun emitirComHistorico(anteriores: List<AdiantamentoContrato>): List<br.andrew.sap.model.self.vendafutura.EventoContrato> {
        val contratos = mock<ContratoVendaFuturaService>()
        val classificacao = mock<AdiantamentoContratoService>()
        val downPayments = mock<DownPaymentService>()
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        val service = EmissaoAdiantamentoVendaFuturaService(contratos, classificacao, downPayments,
            TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true)).also { it.historico = historico.service }
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 1000.0, 1.0, 1000.0, 0.0, 1.0, "UN")), 1, "Cliente", 1)
            .also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(classificacao.inicioDaCondicao(any())).thenReturn(INICIO)
        whenever(classificacao.classificar(1)).thenReturn(anteriores)
        whenever(downPayments.vencimentosPelaCondicao(any(), any(), any())).thenReturn(listOf(
            br.andrew.sap.model.payment.PaymentDueDates(BigDecimal("1000"), LocalDate.parse("2099-01-01"))))
        whenever(downPayments.createAdiantamentoBycontrato(any(), any(), org.mockito.kotlin.anyOrNull(), any(), org.mockito.kotlin.anyOrNull(), any())).thenAnswer {
            val aoCriar = it.getArgument<(br.andrew.sap.model.sap.documents.base.Document) -> Unit>(3)
            aoCriar(br.andrew.sap.model.sap.documents.base.Document("C1", "2027-01-16", listOf(), "1").also { d -> d.docEntry = 9; d.docNum = "90" })
            listOf<String>()
        }
        service.emitir(1)
        return historico.linhas()
    }

    @Test
    fun `primeira emissao registra adiantamento emitido por documento criado`() {
        val linha = emitirComHistorico(listOf()).single()
        assertEquals("ADIANTAMENTO_EMITIDO", linha.U_Tipo)
        assertEquals("ADIANTAMENTO_EMITIDO-ODPI-9-C1", linha.Code)
        assertEquals(90, linha.U_DocNum)
        assertEquals(1, linha.U_Contrato)
    }

    @Test
    fun `emissao com adiantamento valido antes registra saldo emitido`() {
        assertEquals("SALDO_EMITIDO", emitirComHistorico(listOf(linha(1, "400", "0").copy(DocDueDate = "2099-01-01"), cancelado())).single().U_Tipo)
    }

    private fun parcela(valor: String, data: String) = br.andrew.sap.model.payment.PaymentDueDates(BigDecimal(valor), LocalDate.parse(data))

    private fun interrompida(lista: List<AdiantamentoContrato>, downPayments: DownPaymentService): EmissaoAdiantamentoVendaFuturaService {
        whenever(downPayments.vencimentosPelaCondicao(any(), any(), eq(LocalDate.parse("2099-01-01")))).thenReturn(listOf(
            parcela("400", "2099-01-31"), parcela("300", "2099-03-02"), parcela("300", "2099-04-01")))
        return servico(contrato(), lista, downPayments)
    }

    private val primeira = linha(1, "400", "0").copy(DocDueDate = "2099-01-31", DocDate = "2099-01-01")

    @Test
    fun `emissao interrompida gera so as parcelas que faltam, nas datas combinadas`() {
        val downPayments = mock<DownPaymentService>()
        val service = interrompida(listOf(primeira), downPayments)
        assertEquals(listOf(2 to "2099-03-02", 3 to "2099-04-01"), service.previa(1).parcelas.map { it.parcela to it.vencimento })
        assertEquals(null, service.previa(1).bloqueio)
        service.emitir(1, operacao = "op")
        val parcelas = org.mockito.kotlin.argumentCaptor<List<br.andrew.sap.model.payment.PaymentDueDates>>()
        verify(downPayments).createAdiantamentosParcelas(any(), parcelas.capture(), any(), any(), any(), eq("op"), eq(2), any())
        assertEquals(listOf(LocalDate.parse("2099-03-02"), LocalDate.parse("2099-04-01")), parcelas.firstValue.map { it.dueDate })
        verify(downPayments, never()).createAdiantamentoBycontrato(any(), any(), org.mockito.kotlin.anyOrNull(), any(), org.mockito.kotlin.anyOrNull(), any())
    }

    @Test
    fun `parcela que faltou e ja venceu ou vence hoje sai para amanha`() {
        val service = interrompida(listOf(primeira), mock())
        for (hoje in listOf("2099-03-02", "2099-03-05").map(LocalDate::parse))
            assertEquals(listOf(hoje.plusDays(1).toString(), "2099-04-01"),
                service.parcelasQueFaltam(contrato(), listOf(primeira), BigDecimal("600"), hoje)!!.map { it.vencimento })
    }

    @Test
    fun `emissao que parou duas vezes segue reconhecida, com a parcela que passou para o dia seguinte`() {
        val segunda = linha(2, "300", "0").copy(DocDate = "2099-03-05", DocDueDate = "2099-03-06")
        val service = interrompida(listOf(primeira), mock())
        fun faltam(s: AdiantamentoContrato) = service.parcelasQueFaltam(contrato(), listOf(s, primeira), BigDecimal("300"), LocalDate.parse("2099-03-07"))
        assertEquals(listOf(3 to "2099-04-01"), faltam(segunda)?.map { it.parcela to it.vencimento })
        assertEquals(null, faltam(segunda.copy(DocDueDate = "2099-03-07")))
    }

    @Test
    fun `parcela com outro valor, outra data ou titulo devolvido nao e emissao interrompida`() {
        listOf(listOf(primeira.copy(DocTotal = BigDecimal("401"))), listOf(primeira.copy(DocDueDate = "2099-02-01")),
            listOf(primeira, linha(2, "300", "0", devolvido = 1)), listOf(primeira.copy(DocDate = null))).forEach {
            assertEquals(emptyList<ParcelaEmissao>(), interrompida(it, mock()).previa(1).parcelas)
        }
    }

    @Test
    fun `falha depois do primeiro adiantamento e gravado parcial`() {
        val downPayments = mock<DownPaymentService>()
        whenever(downPayments.createAdiantamentoBycontrato(any(), any(), org.mockito.kotlin.anyOrNull(), any(), org.mockito.kotlin.anyOrNull(), any())).thenAnswer {
            it.getArgument<(br.andrew.sap.model.sap.documents.base.Document) -> Unit>(3)(
                br.andrew.sap.model.sap.documents.base.Document("C1", "2027-01-16", listOf(), "1").also { d -> d.docEntry = 9; d.docNum = "90" })
            throw RuntimeException("SAP recusou")
        }
        val erro = assertThrows<br.andrew.sap.services.comercial.operacao.OperacaoParcialException> { servico(contrato(), listOf(), downPayments).emitir(1) }
        assertEquals("GRAVADO_PARCIAL", erro.codigo)
        assertEquals(listOf(br.andrew.sap.services.comercial.operacao.DocumentoGerado("ADIANTAMENTO", 9, 90)), erro.documentos)
    }

    /** Servico de adiantamentos de verdade; so a gravacao no SAP e o BankPlus sao trocados. Devolve o que a emissao gravou. */
    private fun previaEEmissao(contrato: Contrato, lista: List<AdiantamentoContrato>, condicao: Int = 13,
                               condicaoDoPedido: Int? = null,
                               termos: List<Pair<Int, String>> = listOf(30 to "33.33", 60 to "33.33", 90 to "33.34")): Pair<PreviaEmissaoAdiantamento, List<Pair<String, BigDecimal>>> {
        val pedidos = mock<br.andrew.sap.services.documents.OrdersService>()
        val condicoes = mock<br.andrew.sap.services.bank.PaymentTermsTypesService>()
        val banco = mock<BankPlusService>()
        val boletos = mock<StatusBoletoAdiantamentoService>()
        val pedido = br.andrew.sap.model.sap.documents.OrderSales("C1", "2026-11-16", listOf()).also { it.paymentGroupCode = condicaoDoPedido }
        whenever(pedidos.getById(10)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido))))
        whenever(condicoes.getParcelas(condicao)).thenReturn(termos.map { (dias, pct) ->
            OData().mapper.readValue("""{"InstDays":$dias,"InstMonth":0,"InstPrcnt":"$pct"}""", br.andrew.sap.model.payment.PaymentTermsLines::class.java) })
        val real = org.mockito.kotlin.spy(DownPaymentService(mock(), mock(), pedidos, condicoes, banco, mock(), mock(), mock(), mock(),
            mock(), mock(), "VF-ITEM", 79, "none", mock(), mock()))
        val gravadas = mutableListOf<Pair<String, BigDecimal>>()
        org.mockito.kotlin.doAnswer {
            val p = it.getArgument<br.andrew.sap.model.payment.PaymentDueDates>(1)
            gravadas += p.dueDate.toString() to p.value
            br.andrew.sap.model.sap.documents.base.Document("C1", p.dueDate.toString(), listOf(), "1").also { d -> d.docEntry = gravadas.size }
        }.whenever(real).adiantamentosVendaFuturaSave(any(), any(), org.mockito.kotlin.anyOrNull())
        val service = servico(contrato, lista, real).also { it.boletos = boletos }
        val previa = service.previa(1)
        val resultado = service.emitir(1)
        assertEquals(emptyList<String>(), previa.avisos)
        assertEquals(emptyList<String>(), resultado.avisos)
        assertEquals((1..gravadas.size).map { "ADIANTAMENTO" to it }, resultado.documentos.map { it.tipo to it.docEntry })
        verifyNoInteractions(banco, boletos)
        return previa to gravadas
    }

    private fun conferePrevia(previa: PreviaEmissaoAdiantamento, gravadas: List<Pair<String, BigDecimal>>) {
        assertEquals(null, previa.bloqueio)
        assert(gravadas.isNotEmpty())
        assertEquals(gravadas, previa.parcelas.map { it.vencimento to it.valor })
        assertEquals(0, previa.saldo.compareTo(previa.parcelas.sumOf { it.valor }))
    }

    @Test fun `previa da primeira emissao traz as parcelas que a emissao grava`() {
        val (previa, gravadas) = previaEEmissao(contrato().also { it.U_condicaoPagamento = 13 }, emptyList())
        conferePrevia(previa, gravadas)
        assertEquals(listOf(1, 2, 3), previa.parcelas.map { it.parcela })
        assertEquals(CarimboPortal.hoje().plusDays(31).toString(), previa.parcelas.first().vencimento)
        assertEquals(false, previa.retomada)
    }

    @Test fun `parcela a vista vence no dia seguinte a emissao`() {
        val (previa, gravadas) = previaEEmissao(contrato().also { it.U_condicaoPagamento = 13 }, emptyList(), termos = emptyList())
        conferePrevia(previa, gravadas)
        assertEquals(CarimboPortal.hoje().plusDays(1).toString(), previa.parcelas.single().vencimento)
    }

    @Test fun `previa de contrato sem condicao usa a do pedido, como a emissao`() {
        val (previa, gravadas) = previaEEmissao(contrato(), emptyList(), condicao = 21, condicaoDoPedido = 21)
        conferePrevia(previa, gravadas)
        assertEquals(3, previa.parcelas.size)
    }

    @Test fun `previa do saldo traz uma parcela no vencimento do ultimo valido`() {
        // o cancelado cobre o que falta: nao e emissao incompleta
        val antigo = contrato().also { it.U_condicaoPagamento = 13; it.U_dataCriacao = "2026-01-01" }
        val (previa, gravadas) = previaEEmissao(antigo, listOf(linha(1, "800", "0").copy(DocDueDate = "2099-01-01"), cancelado()))
        conferePrevia(previa, gravadas)
        assertEquals("2099-01-01", previa.parcelas.single().vencimento)
        assertEquals(1, previa.parcelas.single().parcela)
        assertEquals(false, previa.retomada)
    }

    @Test fun `previa da retomada traz so o que falta e avisa que e retomada`() {
        val inicio = LocalDate.now().minusDays(1)
        val feita = linha(1, "333.30", "0").copy(DocDate = inicio.toString(), DocDueDate = inicio.plusDays(31).toString())
        val (previa, gravadas) = previaEEmissao(contrato().also { it.U_condicaoPagamento = 13 }, listOf(feita))
        conferePrevia(previa, gravadas)
        assertEquals(listOf(2 to inicio.plusDays(61).toString(), 3 to inicio.plusDays(91).toString()), previa.parcelas.map { it.parcela to it.vencimento })
        assertEquals(true, previa.retomada)
    }

    @Test fun `previa bloqueada nao promete parcela nem retomada`() {
        val previa = servico(contrato(), listOf(linha(1, "1000", "0"))).previa(1)
        assert(previa.bloqueio != null && previa.parcelas.isEmpty() && !previa.retomada)
    }

    @Test fun `falha ao calcular as parcelas bloqueia a previa em vez de mostrar uma lista vazia`() {
        val downPayments = mock<DownPaymentService>()
        whenever(downPayments.parcelasEmissao(any(), any(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.anyOrNull()))
            .thenThrow(IllegalStateException("SAP fora"))
        assert("tente novamente" in servico(contrato(), emptyList(), downPayments).previa(1).bloqueio!!)
    }
}
