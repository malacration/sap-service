package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.CorsConfig
import br.andrew.sap.infrastructure.security.SecurityWebConf
import br.andrew.sap.infrastructure.security.SegurancaDesativadaContasPagar
import br.andrew.sap.infrastructure.security.jwt.JwtHandler
import br.andrew.sap.infrastructure.security.jwt.JwtSecretBean
import br.andrew.sap.infrastructure.security.keycloak.KeycloakJwtService
import br.andrew.sap.infrastructure.security.keycloak.KeycloakProperties
import br.andrew.sap.infrastructure.security.keycloak.KeycloakUserMapper
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.OneTimePasswordService
import br.andrew.sap.services.security.RegrasArquivoService
import br.andrew.sap.services.security.UserPasswordService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.mock.web.MockServletContext
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.support.GenericWebApplicationContext

/** Seguranca real (SecurityWebConf com o rules.yml): gerar o link de atualizacao cadastral exige login; usar o link, nao. */
class ChaveCadastralSemLoginTest {
    private val segredo = JwtSecretBean("chave-hmac-somente-de-teste-".repeat(4))
    private val context = GenericWebApplicationContext().apply {
        val keycloak = KeycloakProperties()
        servletContext = MockServletContext()
        beanFactory.registerSingleton("jwtSecretBean", segredo)
        beanFactory.registerSingleton("ruleService", RegrasArquivoService(DefaultResourceLoader()))
        beanFactory.registerSingleton("userPasswordService", mock(UserPasswordService::class.java))
        beanFactory.registerSingleton("oneTimePasswordService", mock(OneTimePasswordService::class.java))
        beanFactory.registerSingleton("keycloakProperties", keycloak)
        beanFactory.registerSingleton("keycloakJwtService", KeycloakJwtService(keycloak))
        beanFactory.registerSingleton("keycloakUserMapper", mock(KeycloakUserMapper::class.java))
        beanFactory.registerSingleton("corsConfig", CorsConfig(listOf("http://localhost:4200")))
        AnnotatedBeanDefinitionReader(this).register(SegurancaDesativadaContasPagar::class.java, SecurityWebConf::class.java,
            SegurancaDesativadaContasPagarTest.MvcConfig::class.java, Rotas::class.java)
        refresh()
    }
    private val mvc: MockMvc = MockMvcBuilders.webAppContextSetup(context)
        .addFilters<DefaultMockMvcBuilder>(context.getBean("springSecurityFilterChain", jakarta.servlet.Filter::class.java)).build()

    @AfterEach
    fun fechar() { SecurityContextHolder.clearContext(); context.close() }

    private fun resposta(pedido: MockHttpServletRequestBuilder) = mvc.perform(pedido).andReturn().response
    private fun gerarComo(papel: String, rota: MockHttpServletRequestBuilder = get("/business-partners/key/CLI0001/create")) = resposta(rota
        .header("Authorization", JwtHandler(segredo).getToken(User("1", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(4), listOf(papel))).token)).status

    @Test
    fun `sem login ninguem gera o link`() {
        listOf(get("/business-partners/key/CLI0001/create"), head("/business-partners/key/CLI0001/create"),
            get("/business-partners/key/CLI0001/create?x=1"), post("/business-partners/key/CLI0001/create")).forEach {
            val r = resposta(it)
            assertEquals(401, r.status)
            assertTrue("gerou" !in r.contentAsString)
        }
    }

    @Test
    fun `quem recebeu o link continua lendo e gravando sem login`() {
        listOf(get("/business-partners/key/abc"), post("/business-partners/key/abc"), post("/business-partners/key/abc/attachment"))
            .forEach { assertEquals(200, resposta(it).status) }
    }

    @Test
    fun `token vencido ou invalido e 401 na rota protegida, e nao atrapalha a publica`() {
        val fulano = User("1", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(4), listOf("admin"))
        val deOutraChave = JwtHandler(JwtSecretBean("outra-chave-somente-de-teste-".repeat(4))).getToken(fulano).token
        val vencido = io.jsonwebtoken.Jwts.builder().subject("1").expiration(java.util.Date(0))
            .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor("chave-hmac-somente-de-teste-".repeat(4).toByteArray())).compact()
        listOf(deOutraChave, vencido, "lixo").forEach { token ->
            val r = resposta(post("/business-partners/key/CLI0001/create").header("Authorization", token))
            assertEquals(401, r.status)
            assertTrue("sessão expirou" in r.getContentAsString(Charsets.UTF_8) && r.getHeader("WWW-Authenticate") == "Bearer")
            assertEquals(200, resposta(get("/business-partners/key/abc").header("Authorization", token)).status)
        }
    }

    @Test
    fun `recusa por papel passa de novo pela seguranca no erro e continua 403`() {
        val r = resposta(get("/error").with { it.dispatcherType = jakarta.servlet.DispatcherType.ERROR; it })
        assertEquals(403, r.status)
    }

    @Test
    fun `falha interna que chega ao despacho de erro pode aparecer como recusa de acesso`() {
        val r = resposta(post("/error")
            .with { it.dispatcherType = jakarta.servlet.DispatcherType.ERROR; it }
            .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_STATUS_CODE, 500))
        assertEquals(403, r.status)
        assertEquals("""{"mensagem":"Você não tem permissão para acessar este recurso."}""", r.getContentAsString(Charsets.UTF_8))
    }

    @Test
    fun `login do SSO sem cadastro completo e 403 com o motivo`() {
        val r = resposta(post("/business-partners/key/CLI0001/create")
            .requestAttr(br.andrew.sap.infrastructure.security.keycloak.PROVISIONING_ERROR_ATTR, "Sem código de colaborador"))
        assertEquals(403 to "Sem código de colaborador", r.status to r.getContentAsString(Charsets.UTF_8))
    }

    @Test
    fun `com login valem as regras do papel`() {
        assertEquals(200, gerarComo("admin"))
        assertEquals(200, gerarComo("vendedor_admin"))
        listOf("vendedor", "business_partner").forEach { assertEquals(403, gerarComo(it), it) }
    }

    @Test
    fun `pela tela, a regra libera so admin e o papel proprio`() {
        val pelaTela = { post("/business-partners/key/CLI0001/create") }
        listOf("admin", "atualizacao_cadastral").forEach { assertEquals(200, gerarComo(it, pelaTela()), it) }
        // o vendedor_admin passa pela regra larga de parceiros e para no AcessoLinkCadastral
        listOf("vendedor", "cobranca", "business_partner").forEach { assertEquals(403, gerarComo(it, pelaTela()), it) }
    }

    @Test
    fun `boleto da nota exige login, e o cliente que entrou por codigo continua imprimindo`() {
        assertEquals(401, resposta(get("/invoice/5/parcela/1")).status)
        assertEquals(200, gerarComo("business_partner", get("/invoice/5/parcela/1")))
    }

    @Test
    fun `chaves do SSO fora do ar respondem 503 na rota protegida, e a publica segue`() {
        fun pedido(rota: MockHttpServletRequestBuilder) = resposta(rota
            .requestAttr(br.andrew.sap.infrastructure.security.keycloak.SSO_FORA_DO_AR_ATTR, true))
        val r = pedido(post("/business-partners/key/CLI0001/create"))
        assertEquals(503, r.status)
        assertTrue("tente novamente" in r.getContentAsString(Charsets.UTF_8))
        assertEquals(200, pedido(get("/business-partners/key/abc")).status)
    }

    @RestController
    class Rotas {
        @GetMapping("/invoice/{id}/parcela/{parcela}") fun boleto(@PathVariable id: String, @PathVariable parcela: String) = "boleto $id/$parcela"
        @PostMapping("/business-partners/key/{cardCode}/create") fun gerarPelaTela(@PathVariable cardCode: String) = "gerou $cardCode"
        @GetMapping("/business-partners/key/{cardCode}/create") fun gerar(@PathVariable cardCode: String) = "gerou $cardCode"
        @GetMapping("/business-partners/key/{chave}") fun ler(@PathVariable chave: String) = "leu $chave"
        @PostMapping("/business-partners/key/{chave}", "/business-partners/key/{chave}/attachment") fun gravar(@PathVariable chave: String) = "gravou $chave"
    }
}
