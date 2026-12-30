package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EmissaoAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.EncerramentoContratoService
import br.andrew.sap.services.comercial.PreviaEmissaoAdiantamento
import br.andrew.sap.services.comercial.PreviaEmissaoNoPrazo
import br.andrew.sap.services.comercial.PreviaEncerramento
import br.andrew.sap.services.comercial.PreviaEncerramentoNoPrazo
import br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch

/** A previa que passa do prazo vira 409 EM_ANDAMENTO, e a consulta seguinte recebe o resultado da mesma leitura. */
@Timeout(20)
class PreviaEncerramentoNoPrazoTest {
    private val encerramento = mock<EncerramentoContratoService>()
    private val tela = PreviaEncerramentoNoPrazo(encerramento)
    private val sap = CountDownLatch(1)

    private fun resultado(id: Int) = PreviaEncerramento(id, Status.aberto, listOf(), listOf("b$id"))
    private fun lento(fim: () -> PreviaEncerramento = { resultado(1) }) {
        tela.prazo = Duration.ofMillis(50)
        whenever(encerramento.previa(1)).thenAnswer { sap.await(); fim() }
    }
    private fun terminar() { sap.countDown(); tela.prazo = Duration.ofSeconds(10) }

    @Test fun `o prazo cabe no corte do proxy`() = assertTrue(tela.prazo <= Duration.ofMillis(1300))

    @Test fun `no tempo normal cada consulta le de novo`() {
        whenever(encerramento.previa(1)).thenReturn(resultado(1))
        repeat(2) { assertEquals(listOf("b1"), tela.previa(1) { }.bloqueios) }
        verify(encerramento, times(2)).previa(1)
    }

    @Test fun `consultar de novo recebe a mesma leitura uma vez, e outro contrato nao espera por ela`() {
        lento()
        whenever(encerramento.previa(2)).thenReturn(resultado(2))
        repeat(2) { assertThrows<ConsultaEmAndamentoException> { tela.previa(1) { } } }
        tela.prazo = Duration.ofSeconds(10)
        assertEquals(listOf("b2"), tela.previa(2) { }.bloqueios)
        terminar()
        assertEquals(listOf("b1"), tela.previa(1) { }.bloqueios)
        verify(encerramento, times(1)).previa(1)
        tela.previa(1) { }
        verify(encerramento, times(2)).previa(1)
    }

    @Test fun `leitura atrasada nao vale depois da validade`() {
        lento()
        assertThrows<ConsultaEmAndamentoException> { tela.previa(1) { } }
        val terminou = CountDownLatch(1)
        tela.agora = { terminou.countDown(); Instant.now().minusSeconds(60) }   // a leitura termina "ha um minuto"
        terminar()
        terminou.await()
        Thread.sleep(200)   // entre ler a hora e a leitura constar como terminada
        tela.agora = Instant::now
        tela.previa(1) { }
        verify(encerramento, times(2)).previa(1)
    }

    @Test fun `leitura presa e abandonada depois de dois minutos, e a consulta seguinte le de novo`() {
        lento()   // o SAP nunca responde a primeira
        assertThrows<ConsultaEmAndamentoException> { tela.previa(1) { } }
        tela.agora = { Instant.now().plusSeconds(110) }
        assertThrows<ConsultaEmAndamentoException> { tela.previa(1) { } }
        verify(encerramento, times(1)).previa(1)

        tela.agora = { Instant.now().plusSeconds(121) }
        tela.prazo = Duration.ofSeconds(10)
        org.mockito.kotlin.doReturn(resultado(1)).whenever(encerramento).previa(1)
        assertEquals(listOf("b1"), tela.previa(1) { }.bloqueios)
        verify(encerramento, times(2)).previa(1)
        sap.countDown()
    }

    @Test fun `falha depois do prazo chega na consulta seguinte`() {
        lento { throw IllegalArgumentException("odbc fora") }
        assertThrows<ConsultaEmAndamentoException> { tela.previa(1) { } }
        terminar()
        assertEquals("odbc fora", assertThrows<IllegalArgumentException> { tela.previa(1) { } }.message)
    }

    @Test fun `acesso e conferido em toda consulta, e lento tambem respeita o prazo`() {
        lento()
        assertThrows<ConsultaEmAndamentoException> { tela.previa(1) { } }
        terminar()
        val negado = ResponseStatusException(HttpStatus.FORBIDDEN, "nao")
        assertEquals(negado, assertThrows<ResponseStatusException> { tela.previa(1) { throw negado } })

        tela.prazo = Duration.ofMillis(50)
        val acesso = CountDownLatch(1)
        assertThrows<ConsultaEmAndamentoException> { tela.previa(3) { acesso.await() } }
        acesso.countDown()
        verify(encerramento, never()).previa(3)
    }

    @Test fun `emissao - a rota responde 409 EM_ANDAMENTO, repetir junta na mesma leitura e o acesso vale em toda consulta`() {
        val emissao = mock<EmissaoAdiantamentoVendaFuturaService>()
        val previas = PreviaEmissaoNoPrazo(emissao)
        assertTrue(previas.prazo <= Duration.ofMillis(1300))
        val contratos = mock<ContratoVendaFuturaService>()
        val contrato = Contrato(10, "C1", mutableListOf(), 7, "Cliente", 2).also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenAnswer { OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))) }
        whenever(emissao.previa(1)).thenAnswer { sap.await(); PreviaEmissaoAdiantamento(BigDecimal.TEN, BigDecimal.ONE, listOf()) }
        val mvc = MockMvcBuilders.standaloneSetup(PreviaAdiantamentoController(previas, contratos))
            .setControllerAdvice(VendaFuturaStatusHandler()).build()
        fun rota(u: User) = mvc.perform(get("/contrato-venda-futura/1/previa-emissao-adiantamentos").principal(u))
        fun vendedor(id: String) = User(id, "V", UserOriginEnum.SalePerson, "v", "", "", listOf(2), listOf("vendedor"))

        vendedor("7").let { dono ->
            rota(dono)   // comeca a leitura e aquece o parse do contrato, fora da conta do prazo curto
            previas.prazo = Duration.ofMillis(300)
            rota(dono).andExpect(status().isConflict).andExpect(jsonPath("$.codigo").value("EM_ANDAMENTO")).andExpect(jsonPath("$.message").isNotEmpty)
            terminar(); previas.prazo = Duration.ofSeconds(10)
            rota(vendedor("8")).andExpect(status().isForbidden).andExpect(jsonPath("$.mensagem").isNotEmpty)
            rota(dono).andExpect(status().isOk).andExpect(jsonPath("$.saldo").value(1))
        }
        verify(emissao, times(1)).previa(1)
    }

    @Test fun `rota responde 409 com o codigo, e outra recusa vai sem codigo`() {
        val previas = mock<PreviaEncerramentoNoPrazo>()
        val mvc = MockMvcBuilders.standaloneSetup(EncerramentoContratoController(encerramento, mock(), mock(), previas)).build()
        val admin = User("1", "Admin", UserOriginEnum.SalePerson, "a", "", "", listOf(), listOf("admin"))
        val rota = { mvc.perform(get("/contrato-venda-futura/1/encerramento/previa").principal(admin)) }
        whenever(previas.previa(any(), any())).thenThrow(ConsultaEmAndamentoException())
        rota().andExpect(status().isConflict).andExpect(jsonPath("$.codigo").value("EM_ANDAMENTO")).andExpect(jsonPath("$.message").isNotEmpty)
        org.mockito.kotlin.doThrow(IllegalStateException("x")).whenever(previas).previa(any(), any())
        rota().andExpect(status().isConflict).andExpect(jsonPath("$.codigo").doesNotExist())
    }
}
