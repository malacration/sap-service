package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EmissaoAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.ResultadoEmissaoAdiantamento
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.RedisOperacaoStore
import br.andrew.sap.services.comercial.operacao.SituacaoOperacao
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal
import java.util.concurrent.Executor

class EmissaoAdiantamentosOperacaoControllerTest {
    private val redis = mock<ObjectProvider<StringRedisTemplate>>()
    private val store = RedisOperacaoStore(redis)
    private val trava = TravaContratoVendaFutura(redis, true)
    private val executor = ExecutorOperacoesVendaFutura(store, trava, Executor { it.run() })
    private val contratos = mock<ContratoVendaFuturaService>()
    private val emissao = mock<EmissaoAdiantamentoVendaFuturaService>()
    private val controller = EmissaoAdiantamentosOperacaoController(emissao, contratos, executor, store)
    private val vendedor = User("7", "Vendedor", UserOriginEnum.SalePerson, "v", "", "", listOf(), listOf("vendedor"))

    init {
        val contrato = Contrato(10, "C1", mutableListOf(), 7, "Cliente", 2).also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(emissao.emitir(eq(1), any(), any())).thenReturn(ResultadoEmissaoAdiantamento(listOf("aviso")))
    }

    @Test fun `mesma chave e saldo seguem uma unica emissao`() {
        val pedido = PedidoEmissaoAssincrona("chave-0001", BigDecimal("100.00"))
        val primeira = controller.iniciar(1, pedido, vendedor).body!!
        assertEquals(SituacaoOperacao.CONCLUIDO, primeira.situacao)
        assertEquals(listOf("aviso"), controller.operacao(1, primeira.id, vendedor).avisos)
        controller.iniciar(1, PedidoEmissaoAssincrona("chave-0001", BigDecimal("100")), vendedor)
        verify(emissao, times(1)).emitir(eq(1), any(), any())
        assertThrows<IllegalStateException> { controller.iniciar(1, PedidoEmissaoAssincrona("chave-0001", BigDecimal("99")), vendedor) }
    }

    @Test fun `outro vendedor nao pode iniciar`() {
        val outro = User("8", "Outro", UserOriginEnum.SalePerson, "x", "", "", listOf(), listOf("vendedor"))
        assertThrows<org.springframework.web.server.ResponseStatusException> {
            controller.iniciar(1, PedidoEmissaoAssincrona("chave-0001"), outro)
        }
    }

    @Test fun `financeiro pode emitir na propria filial e consultar operacao`() {
        val financeiro = User("9", "Financeiro", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(2), listOf("vf_adiantamento"))
        val resultado = controller.iniciar(1, PedidoEmissaoAssincrona("chave-0002", BigDecimal("100")), financeiro).body!!
        assertEquals(SituacaoOperacao.CONCLUIDO, controller.operacao(1, resultado.id, financeiro).situacao)
        val fora = User("9", "Financeiro", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(4), listOf("vf_adiantamento"))
        assertThrows<org.springframework.web.server.ResponseStatusException> { controller.iniciar(1, PedidoEmissaoAssincrona("chave-0003"), fora) }
        assertThrows<org.springframework.web.server.ResponseStatusException> { controller.operacao(1, resultado.id, fora) }
    }

    /** [lido]: o que o store devolve ao reler a chave que ja existia. */
    private fun recusaDaChave(lido: br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura?): org.springframework.http.ResponseEntity<Map<String, String?>> {
        val outroStore = mock<br.andrew.sap.services.comercial.operacao.OperacaoStore>()
        whenever(outroStore.criar(any())).thenReturn(false)
        whenever(outroStore.buscar("emissao-adiantamentos:1:chave-0009:pedido")).thenReturn(lido)
        val comOutroStore = EmissaoAdiantamentosOperacaoController(emissao, contratos, executor, outroStore)
        val erro = assertThrows<IllegalStateException> { comOutroStore.iniciar(1, PedidoEmissaoAssincrona("chave-0009", BigDecimal("100")), vendedor) }
        verify(emissao, org.mockito.kotlin.never()).emitir(any(), any(), any())
        return comOutroStore.conflito(erro)
    }

    @Test fun `chave que existe mas nao pode ser relida e 409 e nada e emitido`() {
        val resposta = recusaDaChave(null)
        assertEquals(409, resposta.statusCode.value())
        assert(resposta.body!!["message"]!!.contains("verificar a chave"))
    }

    @Test fun `chave guardada para outro contrato e 409 e nada e emitido`() {
        val deOutro = br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura("emissao-adiantamentos:1:chave-0009:pedido", "saldo:100", 2,
            SituacaoOperacao.CONCLUIDO, "Vendedor")
        val resposta = recusaDaChave(deOutro)
        assertEquals(409, resposta.statusCode.value())
        assertEquals("Esta chave já foi usada com outro saldo confirmado", resposta.body!!["message"])
    }
}
