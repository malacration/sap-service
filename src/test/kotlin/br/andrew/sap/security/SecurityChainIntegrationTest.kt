package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.jwt.JwtHandler
import br.andrew.sap.infrastructure.security.jwt.JwtSecretBean
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Configuration
import org.springframework.http.MediaType
import org.springframework.messaging.MessageChannel
import org.springframework.messaging.simp.stomp.StompCommand
import org.springframework.messaging.simp.stomp.StompHeaderAccessor
import org.springframework.messaging.support.MessageBuilder
import org.springframework.security.core.Authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.WebApplicationContext
import java.net.URI
import java.util.Date

@SpringBootTest(classes = [br.andrew.sap.ServiceApplication::class], properties = ["spring.security.disable=false", "sql=false", "jobs.scheduling.enabled=false", "server.servlet.context-path=/v7"])
@Import(SecurityChainIntegrationTest.ProbeConfig::class)
class SecurityChainIntegrationTest {
    @Autowired lateinit var context: WebApplicationContext
    @Autowired lateinit var secret: JwtSecretBean
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("clientInboundChannel") lateinit var inbound: MessageChannel
    private lateinit var mvc: MockMvc

    @BeforeEach fun setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context)
            .addFilters<org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder>(context.getBean("springSecurityFilterChain", jakarta.servlet.Filter::class.java)).build()
    }
    private fun token(role: String = "calculadora", filiais: List<Int> = listOf(2)) = JwtHandler(secret).getToken(
        User("7", "Test", UserOriginEnum.SalePerson, "test", "", "", filiais, listOf(role))).token
    private fun request(path: String, token: String? = null, contextual: Boolean = true): Int {
        val prefix = if (contextual) "/v7" else ""
        val builder = get(URI.create(prefix + path)).contextPath(prefix)
        if (token != null) builder.header("Authorization", token)
        return mvc.perform(builder).andReturn().response.status
    }
    @Test fun `protected paths and variants reject anonymous and unauthorized users`() {
        val paths = listOf("/calculadora-preco/itens/all", "/calculadora-preco/itens/all/", "/calculadora-preco//itens/all", "/calculadora-preco%2Fitens/all", "/calculadora-preco/%2e/itens/all", "/CALCULADORA-PRECO/itens/all", "/calculadora-preco;foo=bar/itens/all")
        for (contextual in listOf(false, true)) for (path in paths) for (jwt in listOf(null, token("vendedor"))) {
            val status = request(path, jwt, contextual)
            assertTrue(status == 400 || status == 401 || status == 403, "$path context=$contextual: $status")
        }
    }
    @Test fun `valid and invalid JWTs pass through real chain and rules`() {
        val allowed = mvc.perform(get("/v7/calculadora-preco/security-probe").contextPath("/v7").header("Authorization", token(filiais = listOf(2, 4)))).andReturn().response
        assertEquals(200, allowed.status)
        assertEquals("[2,4]", allowed.contentAsString)
        assertEquals(403, request("/calculadora-preco/security-probe", token("vendedor")))
        val key = secret.getKey()
        val expired = Jwts.builder().id("7").subject("Test").claim("origin", "SalePerson").claim("username", "test").claim("emailAddress", "").claim("authorities", listOf(mapOf("authority" to "calculadora"))).expiration(Date(0)).signWith(key).compact()
        val wrong = Jwts.builder().subject("Test").signWith(Keys.hmacShaKeyFor("wrong-test-secret-012345678901234567890123456789".toByteArray())).compact()
        for (jwt in listOf("invalid", expired, wrong)) assertTrue(request("/calculadora-preco/security-probe", jwt) in listOf(401, 403))
    }
    @Test fun `login routes dispatch and cors applies`() {
        // Malformed JSON reaches each login filter; an authorization rejection would return 401 or 403.
        for (path in listOf("/logar", "/otp/login")) {
            val result = runCatching { mvc.perform(post("/v7$path").contextPath("/v7").contentType(MediaType.APPLICATION_JSON).content("{")) }
            assertTrue(result.isFailure, "$path did not dispatch to its authentication filter")
        }
        for ((origin, expected) in listOf("http://localhost:4200" to 200, "https://untrusted.invalid" to 403)) {
            val response = mvc.perform(options("/v7/calculadora-preco/security-probe").contextPath("/v7").header("Origin", origin).header("Access-Control-Request-Method", "GET")).andReturn().response
            assertEquals(expected, response.status)
            if (expected == 200) assertEquals(origin, response.getHeader("Access-Control-Allow-Origin"))
        }
    }
    @Test fun `sales dashboard checks JWT filial scope after role authorization`() {
        fun dashboard(role: String, filial: Int) = mvc.perform(
            get("/v7/painel-vendas/v2/kpis").contextPath("/v7")
                .param("dataInicio", "2026-02-02").param("dataFim", "2026-01-01")
                .param("filiais", filial.toString()).header("Authorization", token(role, listOf(2)))
        ).andReturn().response
        val permittedFilial = dashboard("vendedor", 2)
        assertEquals(400, permittedFilial.status)
        assertTrue(permittedFilial.contentAsString.contains("data final"), permittedFilial.contentAsString)
        val deniedFilial = dashboard("vendedor", 99)
        assertEquals(400, deniedFilial.status)
        assertTrue(deniedFilial.contentAsString.contains("filiais selecionadas"), deniedFilial.contentAsString)
        assertEquals(403, dashboard("calculadora", 2).status)
    }
    private fun frame(command: StompCommand, destination: String? = null, authorization: String? = null, principal: java.security.Principal? = null): org.springframework.messaging.Message<ByteArray> {
        val a = StompHeaderAccessor.create(command)
        a.sessionId = "security-test"
        if (destination != null) a.destination = destination
        if (authorization != null) a.setNativeHeader("Authorization", authorization)
        if (principal != null) a.user = principal
        a.setLeaveMutable(true)
        return MessageBuilder.createMessage(ByteArray(0), a.messageHeaders)
    }
    @Test fun `configured inbound channel authenticates and authorizes STOMP`() {
        assertThrows(Exception::class.java) { inbound.send(frame(StompCommand.CONNECT)) }
        assertThrows(Exception::class.java) { inbound.send(frame(StompCommand.CONNECT, authorization = "invalid")) }
        val connect = frame(StompCommand.CONNECT, authorization = token())
        inbound.send(connect)
        val principal = StompHeaderAccessor.wrap(connect).user
        assertNotNull(principal)
        assertDoesNotThrow { inbound.send(frame(StompCommand.SEND, "/calculadora-preco/get-async", principal = principal)) }
        assertThrows(Exception::class.java) { inbound.send(frame(StompCommand.SEND, "/cobranca/titulos", principal = principal)) }
        assertDoesNotThrow { inbound.send(frame(StompCommand.SUBSCRIBE, "/user/queue/test", principal = principal)) }
        assertThrows(Exception::class.java) { inbound.send(frame(StompCommand.SUBSCRIBE, "/queue/other", principal = principal)) }
    }
    @Test fun `api docs stay protected and swagger ui is not shipped`() {
        // Producao serve so o /v3/api-docs (springdoc -api); o swagger-ui (CVE-2026-144292) nao vai no artefato.
        for (path in listOf("/v3/api-docs", "/v3/api-docs/mock-chat-bot")) {
            assertTrue(request(path) in listOf(401, 403), "$path anonymous")
            assertEquals(403, request(path, token("vendedor")), "$path vendedor")
        }
        val docs = mvc.perform(get("/v7/v3/api-docs/mock-chat-bot").contextPath("/v7").header("Authorization", token("admin"))).andReturn().response
        assertEquals(200, docs.status)
        assertTrue(docs.contentAsString.contains("\"openapi\""), docs.contentAsString.take(200))
        assertFalse(org.springframework.util.ClassUtils.isPresent("org.springdoc.webmvc.ui.SwaggerConfig", javaClass.classLoader))
        assertNull(javaClass.classLoader.getResource("META-INF/resources/webjars/swagger-ui"))
        assertNotEquals(200, request("/swagger-ui/index.html", token("admin")))
    }
    @Configuration class ProbeConfig {
        @org.springframework.context.annotation.Bean fun securityProbe() = Probe()
    }
    @RestController class Probe {
        @GetMapping("/calculadora-preco/security-probe") fun probe(auth: Authentication) = (auth as User).bussinesPlace
    }
}
