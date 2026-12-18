package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.security.AuthService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.ClientHttpRequest
import org.springframework.http.client.ClientHttpResponse
import org.springframework.mock.http.client.MockClientHttpRequest
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * PUT tipado do contrato que sai sem os U_portal_* guardados (carimbo desligado, kill switch, nova tentativa)
 * contra um SAP falso com a semantica real do PUT (o campo omitido vira nulo) e nos do Service Layer com
 * metadado novo (conhece os campos) ou velho (recusa os campos).
 */
class RestauracaoAuditoriaPortalTest {
    private val env = SapEnvrioment("http://sap.test", "user", "password", "companyDB")
    private val auth = mock<AuthService>().also {
        whenever(it.executeWithValidSession<Any>(any(), any())).thenAnswer { inv ->
            @Suppress("UNCHECKED_CAST")
            (inv.arguments[1] as (Session) -> Any).invoke(Session("sess-1", "1000", 30))
        }
    }
    private val usuario = User("45", "Fulano", UserOriginEnum.SalePerson, "12345678900", "f@empresa.com.br",
        bussinesPlace = listOf(2)).also { it.employeeId = 123; it.salesPersonCode = 45 }
    private val guardados = linkedMapOf<String, Any?>(
        CarimboPortal.CRIADO_POR to "criador", CarimboPortal.CRIADO_SAP to "E1", CarimboPortal.CRIADO_EMAIL to "c@e.com",
        CarimboPortal.CRIADO_EM to "2026-01-01T10:00:00", CarimboPortal.ALTERADO_POR to "anterior",
        CarimboPortal.ALTERADO_SAP to "E2", CarimboPortal.ALTERADO_EMAIL to "a@e.com", CarimboPortal.ALTERADO_EM to "2026-02-01T10:00:00")

    /** SAP falso de um contrato so (658). Cada requisicao cai no proximo no da fila; fila vazia = no saudavel. */
    private class SapFalso(inicial: Map<String, Any?>) {
        val estado = LinkedHashMap<String, Any?>(inicial)
        val nos = ArrayDeque<Boolean>()
        val metodos = mutableListOf<String>()
        val corpos = mutableListOf<String>()
        private val mapper = JacksonMappers.kotlin()
        private val recusa = """{"error":{"code":-1000,"message":"Invalid property name: U_portal_criado_por"}}"""

        fun responder(req: ClientHttpRequest): ClientHttpResponse {
            val corpo = (req as MockClientHttpRequest).bodyAsString
            val saudavel = nos.removeFirstOrNull() ?: true
            metodos += "${req.method} ${req.uri.path}"
            corpos += corpo
            return when {
                req.uri.path.endsWith("\$batch") -> {
                    val json = corpo.substringAfter("PUT /b1s/v1/AR_CONTRATO_FUTURO(658) HTTP/1.1").substringAfter("\r\n\r\n")
                        .substringBefore("\r\n")
                    if (!saudavel && json.contains("U_portal_")) lote("400 Bad Request", recusa).createResponse(req)
                    else {
                        // PUT: substitui o registro inteiro, o omitido vira nulo
                        val novo = mapper.readValue(json, Map::class.java)
                        val antes = estado.keys.toList()
                        estado.clear()
                        antes.forEach { estado[it] = null }
                        novo.forEach { (k, v) -> estado[k.toString()] = v }
                        lote("204 No Content", "").createResponse(req)
                    }
                }
                req.method == HttpMethod.GET ->
                    if (!saudavel) withStatus(HttpStatus.BAD_REQUEST).body(recusa).createResponse(req)
                    else withSuccess(mapper.writeValueAsString(CarimboPortal.CAMPOS.associateWith { estado[it] }),
                        MediaType.APPLICATION_JSON).createResponse(req)
                req.method == HttpMethod.PATCH -> {
                    if (!saudavel && corpo.contains("U_portal_"))
                        withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(recusa).createResponse(req)
                    else {
                        mapper.readValue(corpo, Map::class.java).forEach { (k, v) -> estado[k.toString()] = v }
                        withStatus(HttpStatus.NO_CONTENT).createResponse(req)
                    }
                }
                req.method == HttpMethod.PUT -> {
                    if (!saudavel && corpo.contains("U_portal_"))
                        withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(recusa).createResponse(req)
                    else {
                        val novo = mapper.readValue(corpo, Map::class.java)
                        val antes = estado.keys.toList()
                        estado.clear()
                        antes.forEach { estado[it] = null }
                        novo.forEach { (k, v) -> estado[k.toString()] = v }
                        withStatus(HttpStatus.NO_CONTENT).createResponse(req)
                    }
                }
                else -> withStatus(HttpStatus.NOT_FOUND).createResponse(req)
            }
        }

        private fun lote(http: String, json: String) = withSuccess(
            "--batchresponse_r\r\nContent-Type: application/http\r\nContent-Transfer-Encoding: binary\r\nContent-ID: 1\r\n\r\n" +
                "HTTP/1.1 $http\r\nContent-Type: application/json\r\n\r\n$json\r\n--batchresponse_r--", MediaType.TEXT_PLAIN)

        fun auditoria() = CarimboPortal.CAMPOS.associateWith { estado[it] }
    }

    private val sap = SapFalso(guardados + mapOf("DocEntry" to 658, "U_cardCode" to "C1"))
    private val restTemplate = RestTemplate(JacksonMappers.restTemplateConverters())
    private val server = MockRestServiceServer.bindTo(restTemplate).build().also {
        it.expect(ExpectedCount.manyTimes(), requestTo(org.hamcrest.Matchers.startsWith("http://sap.test/")))
            .andRespond { req -> sap.responder(req!!) }
    }
    private val contratos = ContratoVendaFuturaService(restTemplate, mock(), mock(), env, auth)
    private var executor: Executor = Executor { it.run() }
    private val restauracao = RestauracaoAuditoriaPortal(env, auth, restTemplate, Unit).also {
        it.executor = Executor { r -> executor.execute(r) }
    }
    private val batch = BatchService(restTemplate, env, mock(), auth, restauracao)

    private fun contrato(): Contrato = OData(linkedMapOf("value" to JacksonMappers.kotlin().writeValueAsString(
        mapOf("DocEntry" to 658, "U_orderDocEntry" to 1, "U_cardCode" to "C1", "AR_CF_LINHACollection" to listOf<Any>(),
            "U_vendedor" to 1, "U_cardName" to "Cliente", "U_filial" to 2) + guardados))).tryGetValue<Contrato>()

    private fun troca() = batch.run(BatchList().add(BatchMethod.PUT, contrato(), contratos))

    @BeforeEach
    fun antes() {
        TipoCarimbo.entries.forEach { CarimboPortal.desativar(it) }
        SecurityContextHolder.getContext().authentication = usuario
    }

    @AfterEach
    fun depois() {
        TipoCarimbo.entries.forEach { CarimboPortal.desativar(it) }
        CarimboPortal.resolver = IdentidadePortal::doLogin
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `sem restauracao o PUT tipado com o carimbo desligado apaga a auditoria - a semantica que o teste reproduz`() {
        BatchService(restTemplate, env, mock(), auth).run(BatchList().add(BatchMethod.PUT, contrato(), contratos))
        assertTrue(sap.auditoria().values.all { it == null }, "${sap.auditoria()}")
    }

    @Test
    fun `kill switch - PUT tipado sai sem os campos, passa, e a auditoria guardada volta`() {
        // rastreio-portal.ativo=false: o carimbo nunca liga
        AtivacaoCarimboPortal(mock(), mock(), mock(), false, "America/Porto_Velho").iniciar()
        CarimboPortal.resolver = IdentidadePortal::doLogin
        assertFalse(CarimboPortal.ativo(TipoCarimbo.CONTRATO))

        assertTrue(troca().single().success)

        assertFalse(sap.corpos.first().contains("U_portal_"), "o PUT nao leva os campos com o carimbo desligado")
        assertEquals(listOf("POST /b1s/v1/\$batch", "GET /b1s/v1/AR_CONTRATO_FUTURO(658)", "PATCH /b1s/v1/AR_CONTRATO_FUTURO(658)"),
            sap.metodos)
        assertEquals(guardados, sap.auditoria())
    }

    @Test
    fun `ja desligado por um no velho - o PUT seguinte num no saudavel e restaurado`() {
        CarimboPortal.ativar(TipoCarimbo.CONTRATO)
        CarimboPortal.conferirRecusa("Invalid property name: U_portal_criado_por")
        assertFalse(CarimboPortal.ativo(TipoCarimbo.CONTRATO))

        assertTrue(troca().single().success)

        assertEquals(1, sap.corpos.count { it.contains("PUT /b1s/v1/AR_CONTRATO_FUTURO") }, "primeira tentativa, sem retry")
        assertEquals(guardados, sap.auditoria())
    }

    @Test
    fun `nos misturados - recusa no velho, retry no saudavel apaga e a restauracao devolve`() {
        CarimboPortal.ativar(TipoCarimbo.CONTRATO)
        sap.nos += listOf(false, true, true, true)

        assertTrue(troca().single().success)

        assertTrue(sap.corpos[0].contains("U_portal_") && !sap.corpos[1].contains("U_portal_"), "retry sem os campos")
        assertEquals(guardados, sap.auditoria())
        assertFalse(CarimboPortal.ativo(TipoCarimbo.CONTRATO))
    }

    @Test
    fun `nos misturados - restauracao que cai num no velho so loga e o resultado continua sucesso`() {
        // PUT no saudavel (apaga), leitura no velho (400): nada a fazer alem do log
        sap.nos += listOf(true, false)
        assertTrue(troca().single().success)
        assertTrue(sap.auditoria().values.all { it == null })
        assertEquals(2, sap.metodos.size)

        // leitura no saudavel, PATCH no velho (recusa os campos): idem
        sap.estado.putAll(guardados)
        sap.metodos.clear()
        sap.nos += listOf(true, true, false)
        assertTrue(troca().single().success)
        assertEquals(3, sap.metodos.size)
        assertTrue(sap.auditoria().values.all { it == null })
    }

    @Test
    fun `PUT carimbado num no saudavel nao precisa de restauracao`() {
        CarimboPortal.ativar(TipoCarimbo.CONTRATO)
        assertTrue(troca().single().success)
        assertEquals(listOf("POST /b1s/v1/\$batch"), sap.metodos)
        assertEquals("criador", sap.estado[CarimboPortal.CRIADO_POR])
        assertEquals("12345678900", sap.estado[CarimboPortal.ALTERADO_POR])
    }

    @Test
    fun `restauracao atrasada nao sobrescreve o grupo que outra gravacao ja carimbou`() {
        val pendentes = mutableListOf<Runnable>()
        executor = Executor { pendentes += it }
        assertTrue(troca().single().success)
        assertTrue(sap.auditoria().values.all { it == null })
        // antes da restauracao rodar, outra troca carimba o alterado (sem e-mail)
        sap.estado[CarimboPortal.ALTERADO_POR] = "novo"
        sap.estado[CarimboPortal.ALTERADO_EM] = "2026-03-01T10:00:00"

        pendentes.single().run()

        assertEquals("criador", sap.estado[CarimboPortal.CRIADO_POR])
        assertEquals("c@e.com", sap.estado[CarimboPortal.CRIADO_EMAIL])
        assertEquals("novo", sap.estado[CarimboPortal.ALTERADO_POR])
        assertNull(sap.estado[CarimboPortal.ALTERADO_EMAIL], "o e-mail do antigo nao se mistura com o novo alterado")
    }

    @Test
    fun `restauracao parada nao segura o resultado da troca`() {
        val lento = RestTemplate(JacksonMappers.restTemplateConverters())
        val entrou = CountDownLatch(1)
        val solta = CountDownLatch(1)
        MockRestServiceServer.bindTo(lento).build()
            .expect(ExpectedCount.manyTimes(), requestTo(org.hamcrest.Matchers.startsWith("http://sap.test/")))
            .andRespond { req -> entrou.countDown(); solta.await(30, TimeUnit.SECONDS); withSuccess("{}", MediaType.APPLICATION_JSON).createResponse(req) }
        // executor de verdade (o padrao do componente), com um SAP que nao responde a restauracao
        val restauracaoLenta = RestauracaoAuditoriaPortal(env, auth, lento, Unit)
        val lote = BatchService(restTemplate, env, mock(), auth, restauracaoLenta)
        try {
            val inicio = System.nanoTime()
            val resposta = lote.run(BatchList().add(BatchMethod.PUT, contrato(), contratos))
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicio)
            assertTrue(resposta.single().success)
            assertTrue(ms < 5_000, "a troca esperou a restauracao: ${ms}ms")
            assertTrue(entrou.await(5, TimeUnit.SECONDS), "a restauracao comecou em outra thread")
        } finally {
            solta.countDown()
        }
    }

    @Test
    fun `restauracao recusada pelo executor nao muda o resultado`() {
        executor = Executor { throw RejectedExecutionException("cheia") }
        val resposta = troca()
        assertTrue(resposta.single().success)
        assertEquals(listOf("POST /b1s/v1/\$batch"), sap.metodos)
    }

    @Test
    fun `PUT direto do servico do contrato tambem restaura`() {
        contratos.restauracao = restauracao
        contratos.put(contrato(), "658")
        assertEquals(listOf("PUT /b1s/v1/AR_CONTRATO_FUTURO(658)", "GET /b1s/v1/AR_CONTRATO_FUTURO(658)",
            "PATCH /b1s/v1/AR_CONTRATO_FUTURO(658)"), sap.metodos)
        assertEquals(guardados, sap.auditoria())
    }

    @Test
    fun `auditoriaOmitida so considera model tipado e o que nao foi no corpo`() {
        val tipado = contrato()
        assertEquals(guardados, CarimboPortal.auditoriaOmitida(TipoCarimbo.CONTRATO, tipado,
            CarimboPortal.carimbar(TipoCarimbo.CONTRATO, tipado, criacao = false, substituicao = true)))
        assertTrue(CarimboPortal.auditoriaOmitida(TipoCarimbo.CONTRATO, tipado, tipado).isEmpty(), "foi tudo no corpo")
        assertTrue(CarimboPortal.auditoriaOmitida(TipoCarimbo.CONTRATO, guardados, mapOf<String, Any>()).isEmpty(), "Map e do cliente")
        assertTrue(CarimboPortal.auditoriaOmitida(TipoCarimbo.CONTRATO, """{"U_portal_criado_por":"x"}""", "{}").isEmpty())
        assertTrue(CarimboPortal.auditoriaOmitida(null, tipado, "{}").isEmpty())
        tipado.U_portal_alterado_email = null
        assertFalse(CarimboPortal.auditoriaOmitida(TipoCarimbo.CONTRATO, tipado,
            CarimboPortal.semCampos(TipoCarimbo.CONTRATO, tipado)).containsKey(CarimboPortal.ALTERADO_EMAIL), "nulo nao se restaura")
    }
}
