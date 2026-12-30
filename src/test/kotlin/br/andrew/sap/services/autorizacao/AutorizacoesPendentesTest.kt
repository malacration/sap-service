package br.andrew.sap.services.autorizacao

import br.andrew.sap.controllers.autorizacao.AutorizacaoController
import br.andrew.sap.controllers.comercial.ConsultaEmAndamentoHandler
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sistema.Autorizacao
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AutorizacoesPendentesTest {
    private fun autorizacao(code: Int, motivo: String) = Autorizacao("17", motivo, "C1", "{}").also { it.Code = code }
    private val service = mock<AutorizacaoService>().also {
        whenever(it.getPendentes()).doReturn(listOf(autorizacao(1, "DESCONTO"), autorizacao(2, "FRETE"), autorizacao(3, "DESCONTO")))
    }
    private val autorizadores = mock<AutorizadorService>().also {
        whenever(it.motivosDe("gerente")).doReturn(setOf("DESCONTO")); whenever(it.podeAutorizar(any(), any())).doReturn(true)
    }
    private val pendentes = AutorizacoesPendentes(service, autorizadores)
    private val mvc = MockMvcBuilders.standaloneSetup(AutorizacaoController(service, autorizadores, pendentes))
        .setControllerAdvice(ConsultaEmAndamentoHandler()).setMessageConverters(JacksonMappers.springHttpConverter()).build()

    private fun usuario(login: String) = User("9", "Gerente", UserOriginEnum.EmployeesInfo, login, bussinesPlace = listOf(2))
    private fun fila(login: String = "gerente") = mvc.perform(get("/autorizacao/pendentes").principal(usuario(login))).andReturn().response
    private fun codigos(corpo: String) = JacksonMappers.kotlin().readTree(corpo).values().map { it["Code"].asString() }

    @Test
    fun `cada um ve so os motivos dele, com uma leitura de cada lista`() {
        assertEquals(listOf("1", "3"), codigos(fila().contentAsString))
        assertEquals(listOf<String>(), codigos(fila("outro").contentAsString))
        verify(service, times(2)).getPendentes()
        verify(autorizadores, times(2)).motivosDe(any())
    }

    @Test
    fun `SAP lento responde 409 EM_ANDAMENTO, e a proxima consulta aproveita a leitura, menos depois de uma decisao`() {
        pendentes.prazo = Duration.ofMillis(150)
        var solta = CountDownLatch(1)
        whenever(service.getPendentes()).thenAnswer { solta.await(5, TimeUnit.SECONDS); listOf(autorizacao(1, "DESCONTO")) }
        val lenta = fila()
        assertEquals(409, lenta.status)
        assertEquals("EM_ANDAMENTO", JacksonMappers.kotlin().readTree(lenta.contentAsString)["codigo"].asString())
        solta.countDown(); pendentes.prazo = Duration.ofSeconds(5)
        assertEquals(listOf("1"), codigos(fila().contentAsString))
        verify(service, times(1)).getPendentes()

        solta = CountDownLatch(1); pendentes.prazo = Duration.ofMillis(150)
        assertEquals(409, fila().status)
        whenever(service.get(1)).doReturn(autorizacao(1, "DESCONTO"))
        whenever(service.rejeitar(any(), any(), org.mockito.kotlin.anyOrNull())).doReturn(autorizacao(1, "DESCONTO"))
        assertEquals(200, mvc.perform(post("/autorizacao/1/rejeitar").principal(usuario("gerente"))).andReturn().response.status)
        solta.countDown(); pendentes.prazo = Duration.ofSeconds(5)
        fila()
        verify(service, times(3)).getPendentes()
    }

    @Test
    fun `historico lento tambem responde 409, e a leitura dele nao se mistura com a fila`() {
        pendentes.prazo = Duration.ofMillis(150)
        var solta = CountDownLatch(1)
        whenever(service.getTodas()).thenAnswer { solta.await(5, TimeUnit.SECONDS); listOf(autorizacao(7, "FRETE")) }
        fun historico() = mvc.perform(get("/autorizacao").principal(usuario("gerente"))).andReturn().response
        val lenta = historico()
        assertEquals(409, lenta.status)
        assertEquals("EM_ANDAMENTO", JacksonMappers.kotlin().readTree(lenta.contentAsString)["codigo"].asString())
        solta.countDown(); pendentes.prazo = Duration.ofSeconds(5)
        assertEquals(listOf("1", "3"), codigos(fila().contentAsString))
        assertEquals(listOf("7"), codigos(historico().contentAsString))
        verify(service, times(1)).getTodas()

        solta = CountDownLatch(1); pendentes.prazo = Duration.ofMillis(150)
        assertEquals(409, historico().status)
        pendentes.decidida(); solta.countDown(); pendentes.prazo = Duration.ofSeconds(5)
        historico()
        verify(service, times(3)).getTodas()
    }
}
