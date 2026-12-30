package br.andrew.sap.controllers.comercial

import br.andrew.sap.controllers.handler.ControllerAdviceExceptionHandler
import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService
import br.andrew.sap.services.comercial.leiturasDeTeste
import br.andrew.sap.services.comercial.troca.ReservasRetiradaVendaFutura
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.OdbcException
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.security.RegrasArquivoService
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** A tela mostra este saldo em vez de refazer a conta. */
class SaldoContratoHttpTest {
    private val odbc = mock<OdbcClient> {
        on { consultar(any(), eq(mapOf("contrato" to 159)), any()) } doReturn QueryResponse(rows = listOf(
            mapOf("Item" to "PAC0000160", "Contratado" to "311", "Entregue" to "312.5", "Reservado" to "0"),
            mapOf("Item" to "PAC0000161", "Contratado" to "10", "Entregue" to "4", "Reservado" to "2")))
        on { consultar(any(), eq(mapOf("contrato" to 1)), any()) } doReturn QueryResponse()
    }
    private val reservas = mock<ReservasRetiradaVendaFutura>()
    private val servico = SaldoContratoVendaFuturaService(odbc, mock(), reservas)
    private val leituras = leiturasDeTeste()
    private val acesso = mock<LeituraContratoVendaFutura>()
    private val controller = ContratoVendaFuturaController(mock(), mock(), mock(), mock(), mock(), mock(),
        mock(), mock(), mock(), mock(), mock(), mock(), 9, mock(), mock(), mock(), mock()).also {
        it.saldoContrato = servico
        it.leitura = acesso
        it.leituras = leituras
    }
    private val mvc = MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(ConsultaEmAndamentoHandler(), VendaFuturaStatusHandler(), ControllerAdviceExceptionHandler(mock(), mock(), mock())).build()
    private fun usuario(papel: String) = User("7", "Fulano", UserOriginEnum.SalePerson, "v", "", "", listOf(2), listOf(papel))

    private fun saldo(contrato: Int) = mvc.perform(get("/contrato-venda-futura/$contrato/saldo").principal(usuario("vendedor")))

    @Test
    fun `saldo de cada item com os nomes que a tela le`() {
        whenever(reservas.emAutorizacao(159)).thenReturn(mapOf("PAC0000161" to BigDecimal("3.5"), "FORA_DO_CONTRATO" to BigDecimal.TEN))
        saldo(159).andExpect(status().isOk).andExpect(corpo("0", "3.5"))
    }

    private fun corpo(primeiro: String, segundo: String) = content().json("""[
        {"item":"PAC0000160","contratado":311,"entregue":312.5,"reservado":0,"aEntregar":-1.5,"aguardandoAutorizacao":$primeiro},
        {"item":"PAC0000161","contratado":10,"entregue":4,"reservado":2,"aEntregar":6,"aguardandoAutorizacao":$segundo}]""", JsonCompareMode.STRICT)

    @Test
    fun `autorizacao ilegivel ou demorada nao esconde o saldo - o campo vai nulo, nao zero`() {
        whenever(reservas.emAutorizacao(159)).thenThrow(IllegalStateException("Autorizacao pendente com payload invalido"))
        saldo(159).andExpect(status().isOk).andExpect(corpo("null", "null"))

        val parada = CountDownLatch(1)
        doAnswer { parada.await(); emptyMap<String, BigDecimal>() }.whenever(reservas).emAutorizacao(159)
        servico.prazoAutorizacoes = Duration.ofMillis(50)
        try { saldo(159).andExpect(status().isOk).andExpect(corpo("null", "null")) } finally { parada.countDown() }
    }

    @Test
    fun `prazo das autorizacoes conta do comeco - saldo que ja gastou o prazo nao espera mais por elas`() {
        val linhas = odbc.consultar("", mapOf("contrato" to 159), 1)
        doAnswer { Thread.sleep(700); linhas }.whenever(odbc).consultar(any(), any(), any())
        servico.prazoAutorizacoes = Duration.ofMillis(600)
        // ja lidas quando o saldo chega: entram, mesmo com o prazo vencido
        doReturn(mapOf("PAC0000161" to BigDecimal("3.5"))).whenever(reservas).emAutorizacao(159)
        saldo(159).andExpect(corpo("0", "3.5"))

        val parada = CountDownLatch(1)
        doAnswer { parada.await(); emptyMap<String, BigDecimal>() }.whenever(reservas).emAutorizacao(159)
        try {
            val inicio = System.nanoTime()
            saldo(159).andExpect(status().isOk).andExpect(corpo("null", "null"))
            val ms = Duration.ofNanos(System.nanoTime() - inicio).toMillis()
            assertTrue(ms < 1200, "levou $ms ms; somando os dois prazos seriam 1300")
        } finally { parada.countDown() }
    }

    @Test
    fun `contrato que nao existe - 404 com mensagem`() {
        saldo(1).andExpect(status().isNotFound).andExpect(jsonPath("$.mensagem", containsString("contrato 1 não foi encontrado")))
    }

    private fun emAndamento(contrato: Int) =
        saldo(contrato).andExpect(status().isConflict).andExpect(jsonPath("$.codigo").value("EM_ANDAMENTO"))

    @Test
    fun `saldo demorado - 409 EM_ANDAMENTO, e a repeticao recebe a mesma leitura`() {
        val linhas = odbc.consultar("", mapOf("contrato" to 159), 1)
        org.mockito.kotlin.clearInvocations(odbc)
        val sap = CountDownLatch(1)
        doAnswer { sap.await(); linhas }.whenever(odbc).consultar(any(), any(), any())
        whenever(reservas.emAutorizacao(159)).thenReturn(mapOf("PAC0000161" to BigDecimal("3.5")))
        leituras.prazo = Duration.ofMillis(200)
        repeat(2) { emAndamento(159) }
        sap.countDown()
        leituras.prazo = Duration.ofSeconds(10)
        saldo(159).andExpect(status().isOk).andExpect(corpo("0", "3.5"))
        verify(odbc, times(1)).consultar(any(), any(), any())
    }

    @Test
    fun `contrato sem itens lido com demora continua 404 na repeticao`() {
        val sap = CountDownLatch(1)
        doAnswer { sap.await(); QueryResponse() }.whenever(odbc).consultar(any(), any(), any())
        leituras.prazo = Duration.ofMillis(200)
        emAndamento(1)
        sap.countDown()
        leituras.prazo = Duration.ofSeconds(10)
        saldo(1).andExpect(status().isNotFound).andExpect(jsonPath("$.mensagem", containsString("contrato 1 não foi encontrado")))
    }

    @Test
    fun `a autorizacao cabe no mesmo prazo, e recusada nao le o saldo`() {
        val sap = CountDownLatch(1)
        doAnswer { sap.await() }.whenever(acesso).exigir(any(), any())
        leituras.prazo = Duration.ofMillis(200)
        try { emAndamento(159) } finally { sap.countDown() }
        leituras.prazo = Duration.ofSeconds(10)
        doAnswer { throw AcessoContratoNegadoException("sem acesso") }.whenever(acesso).exigir(any(), any())
        saldo(159).andExpect(status().isForbidden)
        verifyNoInteractions(odbc)
    }

    @Test
    fun `falha do gateway - 500, nunca saldo zero`() {
        whenever(odbc.consultar(any(), any(), any())).thenThrow(OdbcException("erro_odbc", "Nao foi possivel consultar os dados."))
        saldo(159).andExpect(status().isInternalServerError).andExpect(jsonPath("$[0]").doesNotExist())
        val semValor = mapOf("Item" to "A", "Contratado" to "10", "Entregue" to null, "Reservado" to "0")
        doReturn(QueryResponse(rows = listOf(semValor))).whenever(odbc).consultar(any(), any(), any())
        saldo(159).andExpect(status().isInternalServerError)
    }

    @Test
    fun `mesmo acesso da leitura do contrato`() {
        val regras = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
        listOf("admin", "vendedor", "vendedor_admin", "vf_adiantamento", "vf_devolucao_entrega", "cobranca", "papel_que_nao_existe").forEach {
            assertEquals(regras.isAuthorized("/contrato-venda-futura/159", "get", usuario(it)),
                regras.isAuthorized("/contrato-venda-futura/159/saldo", "get", usuario(it)), it)
        }
        mvc.perform(get("/contrato-venda-futura/159/saldo").principal(TestingAuthenticationToken("x", null))).andExpect(status().isNoContent)
        verifyNoInteractions(odbc)
    }
}
