package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.controllers.comercial.DevolucaoEntregaVendaFuturaController
import br.andrew.sap.controllers.comercial.ItensDevolucaoEntregaController
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.comercial.devolucao.v2.DisponibilidadeDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.LinhaPedidoDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.PedidoDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.PreviaEsperada
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
import br.andrew.sap.services.comercial.operacao.RedisOperacaoStore
import br.andrew.sap.services.comercial.operacao.SituacaoOperacao
import br.andrew.sap.services.comercial.operacao.Submissao
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal

class DevolucaoEntregaVendaFuturaControllerTest {

    private val operacoes = mock<ExecutorOperacoesVendaFutura>()
    private val controller = DevolucaoEntregaVendaFuturaController(mock(), operacoes,
        RedisOperacaoStore(mock<ObjectProvider<StringRedisTemplate>>()), br.andrew.sap.services.comercial.leiturasDeTeste())
    private val usuario = User("2", "Bia", UserOriginEnum.SalePerson, "bia", "", "", listOf(2), listOf("vf_devolucao_entrega"))

    private fun pedido(qtd: Int, previa: String? = "a".repeat(32)) = PedidoDevolucaoEntrega("chave-0001",
        listOf(LinhaPedidoDevolucao(0, "RACAO", BigDecimal(qtd), listOf())),
        previa?.let { PreviaEsperada(it, BigDecimal.TEN, BigDecimal.ZERO) })

    @Test
    fun `mesma chave com outras quantidades e conflito, mesmo corpo reenvia`() {
        whenever(operacoes.iniciarComResultado(any(), any(), any(), any(), any())).doReturn(Submissao(
            OperacaoVendaFutura("devolucao-entrega:270040:chave-0001", "DEVOLUCAO_ENTREGA", 658, SituacaoOperacao.PENDENTE, "Bia"), true))

        assertEquals(HttpStatus.ACCEPTED, controller.devolver(658, 270040, pedido(25), usuario).statusCode)
        controller.devolver(658, 270040, pedido(25), usuario)
        assertThrows<IllegalStateException> { controller.devolver(658, 270040, pedido(30), usuario) }
        // mesma chave com outra previa confirmada tambem e outro pedido
        assertThrows<IllegalStateException> { controller.devolver(658, 270040, pedido(25, "b".repeat(32)), usuario) }

        verify(operacoes, times(2)).iniciarComResultado(eq("devolucao-entrega:270040:chave-0001"), eq("DEVOLUCAO_ENTREGA"), eq(658), any(), any())
    }

    @Test
    fun `concluir retoma a operacao gravada no SAP mesmo com o registro dela concluido`() {
        val service = mock<DevolucaoEntregaVendaFuturaService>()
        val trava = br.andrew.sap.services.comercial.TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true)
        val store = RedisOperacaoStore(mock<ObjectProvider<StringRedisTemplate>>())
        val rotas = DevolucaoEntregaVendaFuturaController(service, ExecutorOperacoesVendaFutura(store, trava) { it.run() }, store,
            br.andrew.sap.services.comercial.leiturasDeTeste())
        assertEquals(HttpStatus.NO_CONTENT, rotas.pendente(658, 270040, usuario).statusCode)
        assertThrows<IllegalStateException> { rotas.concluir(658, 270040, usuario) }

        val id = "devolucao-entrega:270040:chave-antiga"
        store.salvar(OperacaoVendaFutura(id, "DEVOLUCAO_ENTREGA", 658, SituacaoOperacao.CONCLUIDO, "Ana"))
        whenever(service.pendente(658, 270040, usuario)).doReturn(DevolucaoPendente(351225, "4410", id, 2))
        whenever(service.concluir(658, 270040, id, usuario)).doReturn(br.andrew.sap.services.comercial.operacao.ResultadoOperacao(listOf()))
        assertEquals("4410", rotas.pendente(658, 270040, usuario).body!!.docNum)
        val resposta = rotas.concluir(658, 270040, usuario).body!!
        assertEquals(id to SituacaoOperacao.CONCLUIDO, resposta.id to resposta.situacao)
        verify(service).concluir(658, 270040, id, usuario)
    }

    @Test
    fun `sem papel nao emite e chave invalida e recusada`() {
        val vendedor = User("9", "Vic", UserOriginEnum.SalePerson, "vic", "", "", listOf(2), listOf("vendedor"))
        assertThrows<ResponseStatusException> { controller.devolver(658, 270040, pedido(1), vendedor) }
        assertThrows<ResponseStatusException> { controller.concluir(658, 270040, vendedor) }
        assertThrows<ResponseStatusException> { controller.pendente(658, 270040, vendedor) }
        assertThrows<IllegalArgumentException> {
            controller.devolver(658, 270040, PedidoDevolucaoEntrega("x", listOf(LinhaPedidoDevolucao(0, "RACAO", BigDecimal.ONE, listOf()))), usuario)
        }
    }

    @Test
    fun `confirmacao sem a previa e 409 PREVIA_DIVERGENTE sem enfileirar`() {
        val e = assertThrows<PreviaDivergenteException> { controller.devolver(658, 270040, pedido(1, null), usuario) }
        val resposta = controller.conflito(e)
        assertEquals(HttpStatus.CONFLICT, resposta.statusCode)
        assertEquals("PREVIA_DIVERGENTE", resposta.body!!["codigo"])
        verify(operacoes, org.mockito.kotlin.never()).iniciarComResultado(any(), any(), any(), any(), any())
    }

    @Test
    fun `rules libera o POST so para o papel da devolucao e admin`() {
        val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
        fun u(vararg roles: String) = User("1", "X", UserOriginEnum.SalePerson, "x", "", "", listOf(), roles.toList())
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucoes", "post", u("vf_devolucao_entrega")))
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucao/previa", "post", u("vf_devolucao_entrega")))
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucoes", "post", u("admin")))
        assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucoes", "post", u("vendedor")))
        listOf("pendente" to "get", "concluir" to "post").forEach { (rota, metodo) ->
            assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucao/$rota", metodo, u("vf_devolucao_entrega")), rota)
        }
        // a consulta passa pela regra geral de leitura do contrato, e quem recusa o vendedor e o controller (teste acima)
        assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucao/concluir", "post", u("vendedor")))
    }

    @Test
    fun `itens e previa - so admin e vf_devolucao_entrega, e nos itens so a filial da nota`() {
        val notas = mock<InvoiceService>()
        val odbc = mock<OdbcClient>()
        val nota = Invoice("C1", null, listOf(), "4").also { it.docEntry = 270040; it.U_venda_futura = 658 }
        whenever(notas.getById(270040)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota))))
        val itens = ItensDevolucaoEntregaController(DisponibilidadeDevolucaoEntrega(notas, odbc, mock()), br.andrew.sap.services.comercial.leiturasDeTeste())
        listOf("vendedor", "vendedor_admin", "cobranca", "vf_adiantamento").forEach { papel ->
            val u = User("9", "Vic", UserOriginEnum.SalePerson, "vic", "", "", listOf(4), listOf(papel))
            listOf({ itens.itens(658, 270040, u) }, { controller.previaSelecao(658, 270040, pedido(1), u) }).forEach { rota ->
                assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException>(papel) { rota() }.statusCode, papel)
            }
        }
        org.mockito.kotlin.verifyNoInteractions(notas)
        assertTrue("filial" in assertThrows<IllegalArgumentException> { itens.itens(658, 270040, usuario) }.message!!)
        org.mockito.kotlin.verifyNoInteractions(odbc)
    }
}
