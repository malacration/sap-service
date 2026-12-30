package br.andrew.sap.controllers.comercial

import br.andrew.sap.controllers.documents.DownPaymentController
import br.andrew.sap.controllers.documents.FutureDeliverySalesController
import br.andrew.sap.controllers.documents.InvoicesController
import br.andrew.sap.controllers.financeiro.PixController
import br.andrew.sap.controllers.handler.ControllerAdviceExceptionHandler
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.bankplus.Boleto
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.AdiantamentoContratoService
import br.andrew.sap.services.comercial.BoletoBanco
import br.andrew.sap.services.comercial.BoletoBancoContratoService
import br.andrew.sap.services.comercial.CondicaoPagamentoContratoService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.ContratosListaService
import br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService
import br.andrew.sap.services.comercial.SaldoItemContrato
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.comercial.leiturasDeTeste
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import br.andrew.sap.services.uzzipay.TransactionsPixService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.converter.ByteArrayHttpMessageConverter
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.client.HttpClientErrorException

/** Contrato 1: vendedor 7, filial 2. Toda leitura dele, por papel. */
class LeituraContratoVendaFuturaTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val telegram = mock<TelegramRequestService>()
    private val notas = mock<InvoiceService>()
    private val banco = mock<BankPlusService>()
    private val boletos = mock<BoletoBancoContratoService>()
    private val adiantamentos = mock<DownPaymentService>()
    private val verificacaoPix = mock<PixPaymentVerificationService>()
    private val transacoesPix = mock<TransactionsPixService>()
    private val leitura = LeituraContratoVendaFutura(contratos)
    private val prazo = leiturasDeTeste()
    private val saldo = mock<SaldoContratoVendaFuturaService>()
    private val lista = mock<ContratosListaService>()
    private val contrato = Contrato(10, "C1", mutableListOf(), 7, "Cliente", 2).also { it.DocEntry = 1 }
    private val controller = ContratoVendaFuturaController(contratos, mock(), mock(), mock(), mock(), mock(), mock(), mock(),
        mock(), mock(), mock(), mock(), 9, mock(), mock(), mock<CondicaoPagamentoContratoService>().also { whenever(it.preencheNome(any())).doReturn(contrato) }, mock()).also {
        it.leitura = leitura; it.leituras = prazo; it.historico = mock(); it.saldoContrato = saldo; it.lista = lista
        it.statusContrato = mock<StatusContratoVendaFuturaService>(); it.devolvidoPorNota = mock()
    }
    private val mvc = MockMvcBuilders.standaloneSetup(controller, NegociacaoContratoController(mock(), prazo, leitura),
        FutureDeliverySalesController(mock(), mock(), mock(), mock(), mock(), prazo, leitura),
        DownPaymentController(adiantamentos, 0.0).also {
            it.leitura = leitura; it.leituras = prazo; it.classificacao = mock<AdiantamentoContratoService>()
            it.boletosBanco = boletos; it.travaContrato = travaLocal()
        },
        PixController(transacoesPix, notas, verificacaoPix, mock(), adiantamentos, "PIX", 9, 0.0).also { it.leituraContrato = leitura; it.travaPix = travaLocal() },
        BoletoContratoController(leitura, boletos, banco), InvoicesController(notas, banco, mock(), mock(), 0.0))
        .setControllerAdvice(ConsultaEmAndamentoHandler(), br.andrew.sap.controllers.handler.BancoSemRespostaHandler(), AcessoContratoNegadoHandler(), VendaFuturaStatusHandler(), ControllerAdviceExceptionHandler(mock(), telegram, mock()))
        .setMessageConverters(ByteArrayHttpMessageConverter(), JacksonMappers.springHttpConverter()).build()

    init {
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(contratos.getById(9)).thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "", HttpHeaders.EMPTY, byteArrayOf(), null))
        whenever(contratos.getByIdComCabecalho(any())).doReturn(contrato)
        whenever(saldo.paraTela(1)).doReturn(listOf(mock<SaldoItemContrato>()))
    }

    private fun usuario(papel: String, filial: Int = 99, vendedor: Int? = null) =
        User("50", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(filial), listOf(papel)).also { it.salesPersonCode = vendedor }
    private fun ler(rota: String, u: User) = mvc.perform(get(rota).principal(u)).andReturn().response

    private val historico = "/contrato-venda-futura/1/historico"
    private val rotas = listOf("/contrato-venda-futura/1", "/contrato-venda-futura/1/produtos", "/contrato-venda-futura/1/saldo", "/contrato-venda-futura/1?resumo=1", "/contrato-venda-futura/entregas/1",
        "/contrato-venda-futura/1/negociacao", "/future-sales/pedidos/1", "/down-payment/contrato-venda-futura/1", "/down-payment/contrato-venda-futura/1?banco=1", historico)

    @Test
    fun `dono em qualquer filial, vendedor_admin, papeis da venda futura e viewer da filial veem tudo do contrato`() {
        listOf(usuario("admin"), usuario("vendedor", vendedor = 7), usuario("vendedor_admin", 2), usuario("vendedor_admin", vendedor = 7), usuario("vf_adiantamento", 2),
            usuario("vf_devolucao_entrega", 2), usuario("vendedor_viewer", 2)).forEach { u ->
            rotas.forEach { assertTrue(ler(it, u).status != 403, "${u.roles} $it") }
        }
        // o dono e a filial sao lidos do SAP uma vez, e nao uma por rota (a mais e a dos produtos, que le o contrato)
        verify(contratos, times(1 + 7)).getById(1)
    }

    @Test
    fun `os outros recebem 403 com mensagem e sem alerta em todas as leituras`() {
        listOf(usuario("vendedor", 2, vendedor = 8), usuario("vendedor", 2), usuario("vendedor_admin", 4), usuario("vf_adiantamento", 4), usuario("vf_devolucao_entrega", 4),
            usuario("vendedor_viewer", 4), usuario("pix", 2)).forEach { u ->
            rotas.forEach {
                val r = ler(it, u)
                assertEquals(403, r.status, "${u.roles} $it")
                assertTrue("Você não tem permissão para ver este contrato." in r.getContentAsString(Charsets.UTF_8), it)
            }
        }
        verifyNoInteractions(telegram, saldo, boletos, lista)
    }

    @Test
    fun `cobranca sozinha nao ve contrato nenhum`() =
        rotas.forEach { assertEquals(403, ler(it, usuario("cobranca", 2)).status, it) }

    @Test
    fun `viewer vinculado usa filial do colaborador e vendedor viewer tambem usa a carteira`() {
        val viewer = usuario("vendedor_viewer", 2, vendedor = 7).also { it.filiaisColaborador = listOf(4) }
        assertEquals(403, ler("/contrato-venda-futura/1", viewer).status)
        viewer.filiaisColaborador = listOf(2)
        assertEquals(200, ler("/contrato-venda-futura/1", viewer).status)
        viewer.filiaisColaborador = listOf(4)
        viewer.roles += "vendedor"
        assertEquals(200, ler("/contrato-venda-futura/1", viewer).status)
    }

    @Test
    fun `cobranca com consulta e PIX de outra filial nao gera nem consulta ou baixa PIX do contrato`() {
        val u = usuario("cobranca", 4).also { it.roles += listOf("vendedor_viewer", "pix") }
        val adiantamento = DownPayment(contrato.U_cardCode, null, BPL_IDAssignedToInvoice = "2").also {
            it.U_venda_futura = 1
            it.documentInstallments = listOf(Installment(null, 100.0).also { parcela -> parcela.InstallmentId = 1 })
        }
        whenever(adiantamentos.getById(30)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(adiantamento))))

        assertEquals(403, mvc.perform(post("/down-payment/contrato-venda-futura/1/pix").principal(u)).andReturn().response.status)
        verifyNoInteractions(adiantamentos)
        assertEquals(403, ler("/pix/checar-chave/docType/oDownPayments/docEntry/30/parcela/1", u).status)
        verify(adiantamentos).getById(30)
        org.mockito.kotlin.verifyNoMoreInteractions(adiantamentos)
        verifyNoInteractions(verificacaoPix)
    }

    @Test
    fun `admin e quem tem PIX na filial do contrato consultam o PIX dele, sem PIX nao`() {
        val adiantamento = DownPayment(contrato.U_cardCode, null, BPL_IDAssignedToInvoice = "2").also {
            it.U_venda_futura = 1
            it.documentInstallments = listOf(Installment(null, 100.0).also { parcela -> parcela.InstallmentId = 1 })
        }
        whenever(adiantamentos.getById(30)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(adiantamento))))
        whenever(verificacaoPix.conferirManualmente(any<br.andrew.sap.model.sap.documents.base.Document>(), any<Installment>()))
            .thenReturn(br.andrew.sap.model.uzzipay.Transaction("tx"))
        fun consultar(u: User) = ler("/pix/checar-chave/docType/oDownPayments/docEntry/30/parcela/1", u).status

        assertEquals(403, consultar(usuario("vendedor_viewer", 2)))
        verifyNoInteractions(verificacaoPix)
        assertEquals(200, consultar(usuario("admin")))
        assertEquals(200, consultar(usuario("vendedor_viewer", 2).also { it.roles += "pix" }))
    }

    private fun adiantamentoDoPix(contrato: Int?) = DownPayment("C1", null, BPL_IDAssignedToInvoice = "2").also { it.U_venda_futura = contrato }
    private fun consultarTransacao(referencia: String, u: User) = ler("/pix/transaction/$referencia", u).status

    @Test
    fun `consulta do PIX pela referencia segue o contrato do adiantamento e nunca baixa`() {
        whenever(adiantamentos.adiantamentosDoPix("doContrato")).doReturn(listOf(adiantamentoDoPix(1)))
        whenever(transacoesPix.getBy("doContrato")).doReturn(Transaction("doContrato").also { it.paid = true })
        fun pix(papel: String, filial: Int) = usuario(papel, filial).also { it.roles += "pix" }

        listOf(usuario("pix", 2), pix("vendedor_viewer", 4), pix("vendedor", 2), usuario("vendedor_viewer", 2)).forEach {
            assertEquals(403, consultarTransacao("doContrato", it), it.roles.toString())
        }
        verifyNoInteractions(transacoesPix, telegram)
        listOf(usuario("admin"), pix("vendedor_viewer", 2), usuario("vendedor", vendedor = 7).also { it.roles += "pix" }).forEach {
            assertEquals(200, consultarTransacao("doContrato", it), it.roles.toString())
        }
        verifyNoInteractions(verificacaoPix)
    }

    @Test
    fun `referencia sem contrato continua valendo so o papel de PIX`() {
        whenever(adiantamentos.adiantamentosDoPix("doPedido")).doReturn(listOf(adiantamentoDoPix(null)))
        whenever(adiantamentos.adiantamentosDoPix("daNota")).doReturn(listOf())
        listOf("doPedido", "daNota").forEach {
            whenever(transacoesPix.getBy(it)).doReturn(Transaction(it))
            assertEquals(200, consultarTransacao(it, usuario("pix")), it)
        }
        verifyNoInteractions(contratos, verificacaoPix)
    }

    @Test
    fun `referencia escrita de outro jeito vale pela que o banco respondeu, e sem SAP nao ha consulta`() {
        whenever(adiantamentos.adiantamentosDoPix("doContrato")).doReturn(listOf(adiantamentoDoPix(1)))
        whenever(transacoesPix.getBy("doContrato&x=1")).doReturn(Transaction("doContrato"))
        assertEquals(403, consultarTransacao("doContrato&x=1", usuario("pix", 2)))

        whenever(adiantamentos.adiantamentosDoPix("semSap")).thenThrow(org.springframework.web.client.ResourceAccessException("sem SAP"))
        assertEquals(500, consultarTransacao("semSap", usuario("pix", 2)))
        verify(transacoesPix, never()).getBy("semSap")
    }

    @Test
    fun `contrato que nao existe e 404 sem alerta`() {
        assertEquals(404, ler("/contrato-venda-futura/9/saldo", usuario("vendedor", vendedor = 7)).status)
        verifyNoInteractions(telegram)
    }

    private fun noBanco(desfeito: Boolean = false) = BoletoBanco(5, 30, 300, 1, "n", null, null, "Aberto", null, null, desfeito)
    private fun boleto(numero: Int, parcela: Int, status: String) = Boleto().also { it.id = numero; it.numeroDaParcela = parcela; it.statusDescricao = status }

    @Test
    fun `quem ve o contrato imprime o boleto ativo do adiantamento, e so dele`() {
        val rota = "/contrato-venda-futura/1/adiantamentos/30/parcelas/1/boleto"
        whenever(boletos.listar(1)).doReturn(listOf(noBanco()))
        whenever(banco.getBoletosBy(eq("2"), eq("30"), eq(OrigemBoletoEnum.adiantamento), any())).doReturn(listOf(boleto(5, 1, "Aberto"), boleto(6, 1, "Cancelado"), boleto(7, 2, "Aberto")))
        whenever(banco.getPdf(eq("5"), any())).doReturn("%PDF".toByteArray())
        val r = ler(rota, usuario("vendedor_viewer", 2))
        assertEquals(listOf(200, "application/pdf", "%PDF"), listOf(r.status, r.contentType, r.contentAsString))
        assertEquals(403, ler(rota, usuario("vendedor_viewer", 4)).status)
        // adiantamento de outro contrato, parcela que nao existe e adiantamento devolvido
        listOf("/contrato-venda-futura/1/adiantamentos/31/parcelas/1/boleto", "/contrato-venda-futura/1/adiantamentos/30/parcelas/3/boleto")
            .forEach { assertEquals(404, ler(it, usuario("admin")).status, it) }
        whenever(boletos.listar(1)).doReturn(listOf(noBanco(desfeito = true)))
        assertEquals(404, ler(rota, usuario("admin")).status)
        verify(banco, times(1)).getPdf(any(), any())
        verify(banco, never()).geraBoletos(any(), any(), any(), any(), any())
    }

    @Test
    fun `banco fora do ar ou mal configurado e 503 em portugues, sem o texto tecnico`() {
        val nota = Invoice("C1", "2026-12-22", listOf(), "2").also { it.docEntry = 5; it.salesPersonCode = 7 }
        whenever(notas.getById("5")).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota))))
        whenever(boletos.listar(1)).doReturn(listOf(noBanco()))
        listOf(org.springframework.web.client.ResourceAccessException("I/O error on GET request"), IllegalArgumentException("URI is not absolute")).forEach { falha ->
            org.mockito.kotlin.doThrow(falha).whenever(banco).getBoletosBy(any(), any(), any(), any())
            listOf("/contrato-venda-futura/1/adiantamentos/30/parcelas/1/boleto", "/invoice/5/boletos", "/invoice/5/parcela/1").forEach { rota ->
                val r = ler(rota, usuario("admin"))
                val corpo = r.getContentAsString(Charsets.UTF_8)
                assertEquals(503, r.status, rota)
                assertTrue("o banco não respondeu" in corpo && "I/O" !in corpo && "URI" !in corpo, corpo)
            }
        }
        verifyNoInteractions(telegram)
    }

    @Test
    fun `historico com o SAP lento manda consultar de novo, e SAP fora do ar continua erro`() {
        val eventos = controller.historico
        org.mockito.kotlin.doThrow(org.springframework.web.client.ResourceAccessException("lento", java.net.SocketTimeoutException("Read timed out"))).whenever(eventos).listar(1)
        val r = ler(historico, usuario("admin"))
        assertEquals(409, r.status)
        assertTrue("EM_ANDAMENTO" in r.contentAsString, r.contentAsString)
        verifyNoInteractions(telegram)
        org.mockito.kotlin.doThrow(org.springframework.web.client.ResourceAccessException("fora", java.net.ConnectException("refused"))).whenever(eventos).listar(1)
        assertEquals(500, ler(historico, usuario("admin")).status)
    }

    @Test
    fun `boleto da nota - viewer e papeis da venda futura so o da filial deles, os outros papeis como antes`() {
        val nota = Invoice("C1", "2026-12-22", listOf(), "2").also { it.docEntry = 5; it.salesPersonCode = 7 }
        whenever(notas.getById("5")).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota))))
        whenever(banco.getBoletosBy(any(), any(), any(), any())).doReturn(listOf(boleto(8, 1, "Aberto")))
        whenever(banco.getPdf(any(), any())).doReturn("%PDF".toByteArray())
        listOf("/invoice/5/boletos", "/invoice/5/parcela/1").forEach { rota ->
            listOf(usuario("vendedor_viewer", 2), usuario("vf_adiantamento", 2), usuario("vf_devolucao_entrega", 2), usuario("vendedor", 4), usuario("cobranca", 4), usuario("business_partner", 4)).forEach { assertEquals(200, ler(rota, it).status, "${it.roles} $rota") }
            listOf("vendedor_viewer", "vf_adiantamento", "vf_devolucao_entrega").forEach { assertEquals(403, ler(rota, usuario(it, 4)).status, "$it $rota") }
            // ganhar um papel de consulta nao tira da controladoria os boletos que ela ja imprime
            listOf(null, "vendedor_viewer", "vf_adiantamento", "vf_devolucao_entrega").map { papel -> usuario("controladoria", 4).also { it.roles += listOfNotNull(papel) } }
                .forEach { assertEquals(200, ler(rota, it).status, "${it.roles} $rota") }
        }
        verifyNoInteractions(telegram)
    }
}
