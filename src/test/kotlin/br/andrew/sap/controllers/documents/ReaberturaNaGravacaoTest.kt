package br.andrew.sap.controllers.documents

import br.andrew.sap.controllers.comercial.ContratoVendaFuturaController
import br.andrew.sap.controllers.comercial.RetiradaComChave
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.Quotation
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.sap.documents.futura.ItemRetirada
import br.andrew.sap.model.sap.documents.futura.PedidoRetirada
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.services.autorizacao.AutorizacaoService
import br.andrew.sap.services.autorizacao.RegraAutorizacaoService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.comercial.operacao.RedisOperacaoStore
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.DescontoNoCabecalho
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** O contrato com saldo so volta para aberto quando a cotacao ou o pedido vai ser gravado: a recusa e a retida para autorizacao nao mexem no status. */
class ReaberturaNaGravacaoTest {
    private val cotacoes = mock<QuotationsService>()
    private val pedidos = mock<OrdersService>()
    private val contratos = mock<ContratoVendaFuturaService>()
    private val status = mock<StatusContratoVendaFuturaService>()
    private val regras = mock<RegraAutorizacaoService>()
    private val odbc = mock<OdbcClient>()
    private val saldo = SaldoContratoVendaFuturaService(odbc, status, mock())
    private val trava = travaLocal()
    private val desconto = DescontoNoCabecalho(ImpostosDesonerados(listOf(10), listOf(25), listOf(2)))
    private val autorizacoes = spy(AutorizacaoService(mock(), mock(), mock(), cotacoes, pedidos, mock(), mock())).also {
        it.contratos = contratos
        it.saldoContrato = saldo
        it.bloqueioDecisao = mock()
    }
    private val rotaCotacao = QuotationsController(cotacoes, mock(), mock(), mock(), mock(), mock(), mock(), mock(), regras, autorizacoes, false)
        .also { it.travaContrato = trava; it.contratosVendaFutura = contratos; it.descontoNoCabecalho = desconto }
    private val rotaPedido = OrderSalesController(pedidos, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), regras,
        autorizacoes, mock(), false, false)
        .also { it.travaContrato = trava; it.contratosVendaFutura = contratos; it.descontoNoCabecalho = desconto }
    private val adiantamentos = mock<DownPaymentService>()
    private val rotaRetirada = ContratoVendaFuturaController(contratos, mock(), mock(), mock(), mock(), adiantamentos,
        mock(), pedidos, mock(), mock(), mock(), mock(), 9, rotaCotacao, FreteContratoService(mock(), mock(), mock()), mock(), mock()).also {
        it.travaContrato = trava
        it.saldoContrato = saldo
        it.bloqueioDecisao = mock()
        it.classificacaoAdiantamentos = mock()
        it.historico = mock()
        it.retiradaComChave = RetiradaComChave(RedisOperacaoStore(StaticListableBeanFactory().getBeanProvider(StringRedisTemplate::class.java)), odbc, cotacoes)
    }
    private val admin = User("99", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(), listOf("admin"))

    init {
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "Produto", 10.0, 5.0, 10.0, 0.0, 0.0, "SC").also { it.LineId = 0 }), 7, "Cliente", 2)
            .also { it.DocEntry = 658; it.U_status = Status.concluido }
        val lido = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato)))
        whenever(contratos.getById(any<Int>())).thenReturn(lido)
        whenever(contratos.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(listOf(contrato)))))
        whenever(pedidos.getById(10)).thenReturn(OData(linkedMapOf("value" to
            """{"CardCode":"C1","BPL_IDAssignedToInvoice":"2","DocumentLines":[{"ItemCode":"A","Quantity":"5"}]}""")))
        whenever(adiantamentos.getByContratoVendaFutura(any(), any())).thenReturn(listOf())
        whenever(odbc.consultar(any(), any(), any())).thenReturn(QueryResponse(rows = listOf(
            mapOf("Item" to "A", "Contratado" to "5", "Entregue" to "1", "Reservado" to "0"))))
        val gravado = OData(linkedMapOf("value" to """{"CardCode":"C1","DocEntry":501,"DocNum":"9001","BPL_IDAssignedToInvoice":"2","DocumentLines":[]}"""))
        whenever(cotacoes.save(any())).thenReturn(gravado)
        whenever(pedidos.save(any())).thenReturn(gravado)
        doReturn(Autorizacao("COTACAO", "X", "C1", "{}").also { it.Code = 12 }).whenever(autorizacoes).criar(any(), any(), any(), any(), anyOrNull())
    }

    private fun linhas(quantidade: String) = listOf(Product("A", quantidade, "10", 0))
    private fun cotar(quantidade: String = "1") = rotaCotacao.saveForAngular(Quotation("C1", null, linhas(quantidade), "2").also { it.U_venda_futura = 658 }, admin)
    private fun pedir(quantidade: String = "1") = rotaPedido.saveForAngular(OrderSales("C1", null, linhas(quantidade), "2").also { it.U_venda_futura = 658 }, admin)
    private fun retirar(quantidade: Double = 1.0) = rotaRetirada.pedidoRetirada(PedidoRetirada(658, listOf(ItemRetirada("A", quantidade, 0))), admin)

    private fun statusIntacto() = verify(status, never()).atualizar(any(), any(), any(), anyOrNull(), anyOrNull())
    private fun nadaGravado() {
        statusIntacto()
        verify(cotacoes, never()).save(any())
        verify(pedidos, never()).save(any())
    }

    @Test fun `retirada aceita reabre uma vez, antes de gravar a cotacao`() {
        assertEquals(HttpStatus.OK, retirar().statusCode)
        inOrder(status, cotacoes) {
            verify(status).atualizar(eq(658), eq(Status.aberto), eq(Status.concluido), anyOrNull(), anyOrNull())
            verify(cotacoes).save(any())
        }
    }

    @Test fun `retirada recusada por titulo vencido ou saldo nao escreve nada`() {
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows<ResponseStatusException> { retirar(4.5) }.statusCode)
        whenever(contratos.temTituloVencidoNoContrato(any(), any())).thenReturn(true)
        assertEquals(HttpStatus.CONFLICT, assertThrows<ResponseStatusException> { retirar() }.statusCode)
        nadaGravado()
    }

    @Test fun `cotacao e pedido com contrato reabrem uma vez, antes de gravar`() {
        cotar()
        inOrder(status, cotacoes) {
            verify(status).atualizar(eq(658), eq(Status.aberto), eq(Status.concluido), anyOrNull(), anyOrNull())
            verify(cotacoes).save(any())
        }
        org.mockito.kotlin.clearInvocations(status)
        pedir()
        inOrder(status, pedidos) {
            verify(status).atualizar(eq(658), eq(Status.aberto), eq(Status.concluido), anyOrNull(), anyOrNull())
            verify(pedidos).save(any())
        }
    }

    @Test fun `cotacao e pedido recusados por titulo vencido, saldo ou desconto no cabecalho nao escrevem nada`() {
        listOf(::cotar, ::pedir).forEach { gravar -> assertThrows<SituacaoRecusadaException> { gravar("4.5") } }
        assertThrows<SituacaoRecusadaException> {
            rotaCotacao.saveForAngular(Quotation("C1", null, linhas("1"), "2").also { it.U_venda_futura = 658; it.discountPercent = 5.0 }, admin)
        }
        whenever(contratos.temTituloVencidoNoContrato(any(), any())).thenReturn(true)
        listOf(::cotar, ::pedir).forEach { gravar -> assertThrows<SituacaoRecusadaException> { gravar("1") } }
        nadaGravado()
    }

    @Test fun `retida para autorizacao conserva o status ate a aprovacao`() {
        whenever(regras.avaliar(any())).thenReturn("X")
        listOf(retirar(), cotar(), pedir()).forEach { assertEquals(HttpStatus.ACCEPTED, it.statusCode) }
        nadaGravado()
    }
}
