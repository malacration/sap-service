package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.controllers.comercial.DevolucaoEntregaVendaFuturaController
import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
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
        RedisOperacaoStore(mock<ObjectProvider<StringRedisTemplate>>()))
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
    fun `sem papel nao emite e chave invalida e recusada`() {
        val vendedor = User("9", "Vic", UserOriginEnum.SalePerson, "vic", "", "", listOf(2), listOf("vendedor"))
        assertThrows<ResponseStatusException> { controller.devolver(658, 270040, pedido(1), vendedor) }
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
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucao/previa", "get", u("vf_devolucao_entrega")))
        assertTrue(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucoes", "post", u("admin")))
        assertFalse(autorizacao.isAuthorized("/contrato-venda-futura/658/entregas/270040/devolucoes", "post", u("vendedor")))
    }
}
