package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.create.udo.RastreioContratoConfiguration
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.model.entity.UserDefinedObject
import br.andrew.sap.model.enums.YesNo
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.model.sap.sistema.TableMd
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.RedisOperacaoStore
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.structs.UserFieldsMDService
import br.andrew.sap.services.structs.UserObjectsMDService
import br.andrew.sap.services.structs.UserTablesMDService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate
import java.util.concurrent.Executor

private class Alteracao(@com.fasterxml.jackson.annotation.JsonProperty("Comments") val Comments: String) : br.andrew.sap.services.batch.BatchId {
    @com.fasterxml.jackson.annotation.JsonIgnore
    override fun getId(): String = "7"
}

/** O carimbo nos caminhos de gravacao reais: save/update/PUT do EntitiesService, $batch e o job assincrono. */
class CarimboGravacaoTest {
    private val env = SapEnvrioment("http://sap.test", "user", "password", "companyDB")
    private val restTemplate = RestTemplate(JacksonMappers.restTemplateConverters())
    private val server = MockRestServiceServer.bindTo(restTemplate).build()
    private val auth = mock<AuthService>().also {
        whenever(it.executeWithValidSession<Any>(any(), any())).thenAnswer { inv ->
            @Suppress("UNCHECKED_CAST")
            (inv.arguments[1] as (Session) -> Any).invoke(Session("sess-1", "1000", 30))
        }
        whenever(it.sessaoValidaSemEspera()).thenReturn(Session("sess-1", "1000", 30))
    }
    private val cotacoes = QuotationsService(env, restTemplate, auth)
    private val usuario = User("45", "Fulano", UserOriginEnum.SalePerson, "12345678900", "f@empresa.com.br",
        bussinesPlace = listOf(2)).also { it.employeeId = 123; it.salesPersonCode = 45 }

    @BeforeEach
    fun antes() {
        TipoCarimbo.entries.forEach { CarimboPortal.ativar(it) }
        SecurityContextHolder.getContext().authentication = usuario
    }

    @AfterEach
    fun depois() {
        TipoCarimbo.entries.forEach { CarimboPortal.desativar(it) }
        CarimboPortal.resolver = IdentidadePortal::doLogin
        SecurityContextHolder.clearContext()
    }

    private fun corpoTem(vararg trechos: String) = org.springframework.test.web.client.RequestMatcher { req ->
        val corpo = (req as org.springframework.mock.http.client.MockClientHttpRequest).bodyAsString
        trechos.forEach { assertTrue(corpo.contains(it), "faltou $it em $corpo") }
    }

    private fun corpoSem(vararg trechos: String) = org.springframework.test.web.client.RequestMatcher { req ->
        val corpo = (req as org.springframework.mock.http.client.MockClientHttpRequest).bodyAsString
        trechos.forEach { assertFalse(corpo.contains(it), "nao devia ter $it em $corpo") }
    }

    @Test
    fun `POST do servico com carimbo leva criado e alterado`() {
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations")).andExpect(method(HttpMethod.POST))
            .andExpect(corpoTem("\"CardCode\":\"C1\"", "\"U_portal_criado_por\":\"12345678900\"", "\"U_portal_criado_sap\":\"E123/V45\"",
                "\"U_portal_alterado_por\":\"12345678900\"", "\"U_portal_criado_email\":\"f@empresa.com.br\""))
            .andRespond(withSuccess("""{"DocEntry":1}""", MediaType.APPLICATION_JSON))
        cotacoes.save(br.andrew.sap.model.sap.documents.base.Document("C1", "2027-01-01", listOf(), "2"))
        server.verify()
    }

    @Test
    fun `PATCH e PUT levam so o alterado`() {
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations(7)")).andExpect(method(HttpMethod.PATCH))
            .andExpect(corpoTem("\"Comments\":\"x\"", "\"U_portal_alterado_por\":\"12345678900\""))
            .andExpect(corpoSem("U_portal_criado"))
            .andRespond(withSuccess())
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations(7)")).andExpect(method(HttpMethod.PUT))
            .andExpect(corpoTem("\"U_portal_alterado_em\""))
            .andExpect(corpoSem("U_portal_criado"))
            .andRespond(withSuccess())
        cotacoes.update("""{"Comments":"x"}""", "7")
        cotacoes.put(mapOf("Comments" to "y"), "7")
        server.verify()
    }

    @Test
    fun `desligado manda o corpo como sempre`() {
        CarimboPortal.desativar(TipoCarimbo.DOCUMENTO)
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations(7)"))
            .andExpect(content().json("""{"Comments":"x"}""", org.springframework.test.json.JsonCompareMode.STRICT))
            .andRespond(withSuccess())
        cotacoes.update("""{"Comments":"x"}""", "7")
        server.verify()
    }

    private val recusaCarimbo = """{"error":{"code":-1000,"message":"Invalid property name: U_portal_alterado_por"}}"""

    @Test
    fun `SAP que recusa o campo do rastreio desliga o carimbo e a mesma gravacao vai de novo sem os campos`() {
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations(7)")).andExpect(corpoTem("U_portal_alterado_por"))
            .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(recusaCarimbo))
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations(7)")).andExpect(method(HttpMethod.PATCH))
            .andExpect(content().json("""{"Comments":"x"}""", org.springframework.test.json.JsonCompareMode.STRICT))
            .andRespond(withSuccess())
        cotacoes.update("""{"Comments":"x"}""", "7")
        server.verify()
        assertFalse(CarimboPortal.ativo(TipoCarimbo.DOCUMENTO))
    }

    @Test
    fun `POST recusado pelo campo do rastreio cria o documento na segunda tentativa`() {
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations")).andExpect(corpoTem("U_portal_criado_por"))
            .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(recusaCarimbo))
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations")).andExpect(corpoSem("U_portal_"))
            .andRespond(withSuccess("""{"DocEntry":9}""", MediaType.APPLICATION_JSON))
        assertEquals(9, cotacoes.save(br.andrew.sap.model.sap.documents.base.Document("C1", "2027-01-01", listOf(), "2"))["DocEntry"])
        server.verify()
    }

    @Test
    fun `outra recusa do SAP nao repete a gravacao nem desliga o carimbo`() {
        server.expect(requestTo("http://sap.test/b1s/v1/Quotations(7)"))
            .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                .body("""{"error":{"code":-5002,"message":"Quantity invalida"}}"""))
        assertThrows<HttpClientErrorException> { cotacoes.update("""{"Comments":"x"}""", "7") }
        server.verify()
        assertTrue(CarimboPortal.ativo(TipoCarimbo.DOCUMENTO))
    }

    private fun respostaBatch(http: String, json: String) =
        "--batchresponse_r\r\nContent-Type: application/http\r\nContent-Transfer-Encoding: binary\r\nContent-ID: 1\r\n\r\n" +
            "HTTP/1.1 $http\r\nContent-Type: application/json\r\n\r\n$json\r\n--batchresponse_r--"

    private val restauracao = RestauracaoAuditoriaPortal(env, auth, restTemplate, Unit).also { it.executor = Executor { r -> r.run() } }

    private fun batchService() = BatchService(restTemplate, env, mock(), auth, restauracao)

    private fun leituraDaAuditoria(json: String = "{}") {
        server.expect(requestTo(org.hamcrest.Matchers.startsWith("http://sap.test/b1s/v1/AR_CONTRATO_FUTURO(658)?\$select=U_portal_")))
            .andExpect(method(HttpMethod.GET))
            .andRespond(withSuccess(json, MediaType.APPLICATION_JSON).header("ETag", "W/\"7\""))
    }

    private fun umItem() = BatchList().add(BatchMethod.POST,
        br.andrew.sap.model.sap.documents.base.Document("C1", "2027-01-01", listOf(), "2"), cotacoes)

    @Test
    fun `batch de um changeset recusado pelo campo do rastreio vai de novo sem os campos`() {
        server.expect(requestTo("http://sap.test/b1s/v1/\$batch")).andExpect(corpoTem("U_portal_criado_por"))
            .andRespond(withSuccess(respostaBatch("400 Bad Request", recusaCarimbo), MediaType.TEXT_PLAIN))
        server.expect(requestTo("http://sap.test/b1s/v1/\$batch")).andExpect(corpoSem("U_portal_"))
            .andRespond(withSuccess(respostaBatch("201 Created", """{"DocEntry":9}"""), MediaType.TEXT_PLAIN))
        val resposta = batchService().run(umItem())
        server.verify()
        assertTrue(resposta.single().success)
        assertFalse(CarimboPortal.ativo(TipoCarimbo.DOCUMENTO))
    }

    @Test
    fun `retry do PUT omite campos desconhecidos e restaura auditoria depois do sucesso`() {
        val contratos = br.andrew.sap.services.comercial.ContratoVendaFuturaService(restTemplate, mock(), mock(), env, auth)
        val json = """{"DocEntry":658,"U_orderDocEntry":1,"U_cardCode":"C1","AR_CF_LINHACollection":[],
            "U_vendedor":1,"U_cardName":"Cliente","U_filial":2,"U_portal_criado_por":"criador",
            "U_portal_criado_sap":"E1","U_portal_criado_email":"c@e.com","U_portal_criado_em":"2026-01-01",
            "U_portal_alterado_por":"anterior","U_portal_alterado_sap":"E2","U_portal_alterado_email":"a@e.com",
            "U_portal_alterado_em":"2026-02-01"}"""
        val contrato = br.andrew.sap.infrastructure.odata.OData(linkedMapOf("value" to json))
            .tryGetValue<br.andrew.sap.model.self.vendafutura.Contrato>()
        server.expect(requestTo("http://sap.test/b1s/v1/\$batch"))
            .andExpect(corpoTem("PUT /b1s/v1/AR_CONTRATO_FUTURO(658)", "\"U_portal_alterado_por\":\"12345678900\""))
            .andRespond(withSuccess(respostaBatch("400 Bad Request", recusaCarimbo), MediaType.TEXT_PLAIN))
        server.expect(requestTo("http://sap.test/b1s/v1/\$batch"))
            .andExpect(corpoTem("PUT /b1s/v1/AR_CONTRATO_FUTURO(658)"))
            .andExpect(corpoSem("U_portal_"))
            .andRespond(withSuccess(respostaBatch("204 No Content", ""), MediaType.TEXT_PLAIN))
        leituraDaAuditoria()
        server.expect(requestTo("http://sap.test/b1s/v1/AR_CONTRATO_FUTURO(658)"))
            .andExpect(method(HttpMethod.PATCH))
            .andExpect(header("If-Match", "W/\"7\""))
            .andExpect(content().json("""{"U_portal_criado_por":"criador","U_portal_criado_sap":"E1",
                "U_portal_criado_email":"c@e.com","U_portal_criado_em":"2026-01-01",
                "U_portal_alterado_por":"anterior","U_portal_alterado_sap":"E2",
                "U_portal_alterado_email":"a@e.com","U_portal_alterado_em":"2026-02-01"}""", org.springframework.test.json.JsonCompareMode.STRICT))
            .andRespond(withSuccess())
        assertTrue(batchService().run(BatchList().add(BatchMethod.PUT, contrato, contratos)).single().success)
        server.verify()
        val tentativaSeguinte = batchService().body("later", BatchList().add(BatchMethod.PUT, contrato, contratos)).toString(Charsets.UTF_8)
        assertFalse(tentativaSeguinte.contains("U_portal_"), "stamping stays off without retained fields")
    }

    @Test
    fun `recusa do patch de restauracao e apenas registrada`() {
        val contratos = br.andrew.sap.services.comercial.ContratoVendaFuturaService(restTemplate, mock(), mock(), env, auth)
        val contrato = br.andrew.sap.infrastructure.odata.OData(linkedMapOf("value" to """{"DocEntry":658,"U_orderDocEntry":1,
            "U_cardCode":"C1","AR_CF_LINHACollection":[],"U_vendedor":1,"U_cardName":"Cliente","U_filial":2,
            "U_portal_criado_por":"criador"}""")).tryGetValue<br.andrew.sap.model.self.vendafutura.Contrato>()
        server.expect(requestTo("http://sap.test/b1s/v1/\$batch"))
            .andRespond(withSuccess(respostaBatch("400 Bad Request", recusaCarimbo), MediaType.TEXT_PLAIN))
        server.expect(requestTo("http://sap.test/b1s/v1/\$batch"))
            .andExpect(corpoSem("U_portal_"))
            .andRespond(withSuccess(respostaBatch("204 No Content", ""), MediaType.TEXT_PLAIN))
        leituraDaAuditoria()
        server.expect(requestTo("http://sap.test/b1s/v1/AR_CONTRATO_FUTURO(658)"))
            .andExpect(method(HttpMethod.PATCH))
            .andExpect(header("If-Match", "W/\"7\""))
            .andExpect(corpoTem("\"U_portal_criado_por\":\"criador\""))
            .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(recusaCarimbo))
        assertTrue(batchService().run(BatchList().add(BatchMethod.PUT, contrato, contratos)).single().success)
        server.verify()
    }

    @Test
    fun `batch com outra recusa ou com varios changesets nao e repetido`() {
        server.expect(requestTo("http://sap.test/b1s/v1/\$batch"))
            .andRespond(withSuccess(respostaBatch("400 Bad Request", """{"error":{"code":-5002,"message":"Quantity"}}"""), MediaType.TEXT_PLAIN))
        assertThrows<br.andrew.sap.services.batch.BatchRecusadoException> { batchService().run(umItem()) }
        server.verify()
        server.reset()
        // dois changesets: o outro pode ter gravado e a resposta nao diz qual falhou
        server.expect(requestTo("http://sap.test/b1s/v1/\$batch"))
            .andRespond(withSuccess(respostaBatch("400 Bad Request", recusaCarimbo), MediaType.TEXT_PLAIN))
        assertThrows<br.andrew.sap.services.batch.BatchRecusadoException> { batchService().run(listOf(umItem(), umItem())) }
        server.verify()
        assertFalse(CarimboPortal.ativo(TipoCarimbo.DOCUMENTO), "desligado para a proxima tentativa")
    }

    @Test
    fun `leitura de prova diz se o Service Layer conhece os campos`() {
        server.expect(requestTo(org.hamcrest.Matchers.containsString("\$select=U_portal_criado_por")))
            .andRespond(withSuccess("""{"value":[]}""", MediaType.APPLICATION_JSON))
        server.expect(requestTo(org.hamcrest.Matchers.containsString("\$select=")))
            .andRespond(withStatus(HttpStatus.BAD_REQUEST))
        assertTrue(cotacoes.reconheceCampos(CarimboPortal.CAMPOS))
        assertFalse(cotacoes.reconheceCampos(CarimboPortal.CAMPOS))
    }

    @Test
    fun `batch carimba o POST e o PATCH do servico com carimbo`() {
        val batch = BatchService(mock(), env, mock(), auth)
        val corpo = batch.body("t", BatchList()
            .add(BatchMethod.POST, br.andrew.sap.model.sap.documents.base.Document("C1", "2027-01-01", listOf(), "2"), cotacoes)
            .add(BatchMethod.PATCH, Alteracao("x"), cotacoes)).toString(Charsets.UTF_8)
        val partes = corpo.split("POST /b1s/v1/Quotations", "PATCH /b1s/v1/Quotations")
        assertTrue(partes[1].contains("U_portal_criado_por"), corpo)
        assertTrue(partes[2].contains("U_portal_alterado_por") && !partes[2].contains("U_portal_criado_por"), corpo)
    }

    @Test
    fun `batch com payload em texto JSON manda o objeto, carimbado ou nao`() {
        val batch = BatchService(mock(), env, mock(), auth)
        fun corpoDoItem(): String {
            val corpo = batch.body("t", BatchList().add(BatchMethod.POST, """{"CardCode":"C1","U_portal_criado_por":"forjado"}""", cotacoes))
                .toString(Charsets.UTF_8)
            val json = corpo.substringAfter("POST /b1s/v1/Quotations HTTP/1.1").substringAfter("\r\n\r\n").substringBefore("\r\n")
            return json
        }
        listOf(true, false).forEach { ligado ->
            if (ligado) CarimboPortal.ativar(TipoCarimbo.DOCUMENTO) else CarimboPortal.desativar(TipoCarimbo.DOCUMENTO)
            val json = corpoDoItem()
            val lido = JacksonMappers.kotlin().readTree(json)
            assertTrue(lido.isObject, "ligado=$ligado: $json")
            assertEquals("C1", lido["CardCode"].asText())
            assertEquals(if (ligado) "12345678900" else null, lido["U_portal_criado_por"]?.asText(), json)
        }
        // servico sem carimbo: o texto vai como esta
        val semCarimbo = BatchService(mock(), env, mock(), auth)
        assertEquals("""{"a":1}""", semCarimbo.corpoJson("""{"a":1}"""))
        assertEquals("""{"a":1}""", semCarimbo.corpoJson(mapOf("a" to 1)))
    }

    @Test
    fun `job assincrono do contrato roda com o usuario de quem pediu`() {
        SecurityContextHolder.getContext().authentication = usuario
        val pendentes = mutableListOf<Runnable>()
        val redis = mock<ObjectProvider<StringRedisTemplate>>()
        val executor = ExecutorOperacoesVendaFutura(RedisOperacaoStore(redis), TravaContratoVendaFutura(redis, true), Executor { pendentes += it })
        var visto: Any? = null
        executor.iniciar("op-r", "DEVOLUCAO", 1, "Fulano") { visto = SecurityContextHolder.getContext().authentication; listOf() }
        val worker = Thread { pendentes.single().run() }
        worker.start(); worker.join()
        assertEquals(usuario, visto)
    }

    @Test
    fun `campos e historico sao declarados pela arquitetura de UDF e UDO`() {
        val tabelas = mock<UserTablesMDService>()
        val campos = mock<UserFieldsMDService>()
        val objetos = mock<UserObjectsMDService>()
        RastreioContratoConfiguration(tabelas, campos, objetos)
        val declarados = argumentCaptor<FieldMd>().also { verify(campos, org.mockito.kotlin.atLeast(1)).findOrCreate(it.capture()) }.allValues
        val portal = CarimboPortal.CAMPOS.map { it.removePrefix("U_") }
        listOf("OINV", "@AR_CONTRATO_FUTURO").forEach { tabela ->
            assertEquals(portal.toSet(), declarados.filter { it.tableName == tabela }.map { it.name }.toSet(), tabela)
        }
        assertEquals(setOf("Contrato", "Tipo", "Nome", "Usuario", "EmpId", "SlpCode", "Email", "Data", "Hora", "DocTipo",
            "DocEntry", "DocNum", "Valor", "FreteAntes", "FreteDepois", "Detalhe"),
            declarados.filter { it.tableName == "@AR_CF_EVENTO" }.map { it.name }.toSet())
        assertEquals(254, declarados.single { it.name == "Detalhe" }.size)
        assertEquals("AR_CF_EVENTO", argumentCaptor<TableMd>().also { verify(tabelas).findOrCreate(it.capture()) }.firstValue.tableName)
        val udo = argumentCaptor<UserDefinedObject>().also { verify(objetos).findOrCreate(it.capture()) }.firstValue
        assertEquals("AR_CF_EVENTO", udo.Code)
        assertEquals(YesNo.tNO, udo.CanDelete)
    }
}
