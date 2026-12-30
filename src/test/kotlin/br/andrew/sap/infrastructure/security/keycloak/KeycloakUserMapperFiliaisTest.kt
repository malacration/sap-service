package br.andrew.sap.infrastructure.security.keycloak

import br.andrew.sap.infrastructure.configurations.CacheConfigurationProperties
import br.andrew.sap.model.sap.cadastro.Branch
import br.andrew.sap.services.cadastro.BussinessPlaceService
import br.andrew.sap.services.cadastro.EmployeesInfoService
import br.andrew.sap.services.cadastro.filiaisDoUsuario
import br.andrew.sap.services.security.Rule
import br.andrew.sap.services.security.interfaces.RuleService
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.jsonwebtoken.Jwts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.slf4j.LoggerFactory
import org.springframework.cache.annotation.Cacheable

/** Filiais do usuario SSO vem so do cadastro do SAP; as roles `filial-*` sao ignoradas. */
class KeycloakUserMapperFiliaisTest {

    private val rules = object : RuleService {
        override fun get(role: String) = if (role == "producao" || role == "vendedor_viewer") listOf(Rule("/**", "*")) else listOf()
    }
    private val properties = KeycloakProperties().apply { clientId = "sapvema" }

    // Mockito devolve 0 (nao null) para Int?; o servico real devolve null sem vendedor.
    private fun semVendedor() = mock<EmployeesInfoService> { on { getSalesPersonCodeByEmployeeId(any()) } doReturn null }

    private fun claims(vararg roles: String) = Jwts.claims()
        .subject("u1")
        .add("sap_code", "606")
        .add("resource_access", mapOf("sapvema" to mapOf("roles" to listOf("producao") + roles)))
        .build()

    @Test
    fun `colaborador usa a atribuicao de filial do SAP`() {
        val places = mock<BussinessPlaceService> {
            on { getFilialByEmployee(606) } doReturn listOf(Branch(2, "Matriz"), Branch(4, "AC"))
        }
        val user = KeycloakUserMapper(properties, semVendedor(), rules, places).toUser(claims())

        assertEquals(listOf(2, 4), user.bussinesPlace)
        verify(places, never()).getFilialBySalesPerson(any())
    }

    @Test
    fun `colaborador vinculado a vendedor usa so a filial do vendedor`() {
        val employees = mock<EmployeesInfoService> { on { getSalesPersonCodeByEmployeeId(606) } doReturn 77 }
        val places = mock<BussinessPlaceService> {
            on { getFilialBySalesPerson(77) } doReturn listOf(Branch(11, "RO"))
        }
        val user = KeycloakUserMapper(properties, employees, rules, places).toUser(claims("filial-11-ro", "filial-18-rr"))

        assertEquals(listOf(11), user.bussinesPlace)
        assertNull(user.avisoFilial())
    }

    @Test
    fun `quem tinha a filial so pela role fica sem filial, e a tela diz o que falta no SAP`() {
        val places = mock<BussinessPlaceService> {
            on { getFilialByEmployee(any()) } doReturn listOf()
            on { getFilialBySalesPerson(any()) } doReturn listOf()
        }
        val colaborador = KeycloakUserMapper(properties, semVendedor(), rules, places).toUser(claims("filial-2-matriz"))
        assertEquals(listOf<Int>(), colaborador.bussinesPlace)
        assertEquals(listOf<Int>(), places.filiaisDoUsuario(colaborador).map { it.BPLId })
        assertTrue(colaborador.avisoFilial()!!.contains("cadastro de colaborador no SAP"), colaborador.avisoFilial())

        val employees = mock<EmployeesInfoService> { on { getSalesPersonCodeByEmployeeId(606) } doReturn 77 }
        val vendedor = KeycloakUserMapper(properties, employees, rules, places).toUser(claims("filial-2-matriz"))
        assertEquals(listOf<Int>(), vendedor.bussinesPlace)
        assertTrue(vendedor.avisoFilial()!!.contains("cadastro do vendedor vinculado"), vendedor.avisoFilial())
        vendedor.roles = listOf("admin")
        assertNull(vendedor.avisoFilial(), "o admin nao depende de filial")
    }

    @Test
    fun `role de filial que o SAP nao confirma gera uma linha no log, so com os codigos`() {
        val log = LoggerFactory.getLogger(KeycloakUserMapper::class.java) as Logger
        val linhas = ListAppender<ILoggingEvent>().also { it.start(); log.addAppender(it) }
        try {
            val places = mock<BussinessPlaceService> { on { getFilialByEmployee(606) } doReturn listOf(Branch(2, "Matriz")) }
            val mapper = KeycloakUserMapper(properties, semVendedor(), rules, places)
            repeat(3) { mapper.toUser(claims("filial-2-matriz", "filial-18-rr", "filial-11-ro")) }
            mapper.toUser(claims("filial-2-matriz"))
            assertEquals(listOf("Role de filial do Keycloak fora das filiais do login no SAP, ignorada: colaborador=606 filiais=[11, 18]"),
                linhas.list.map { it.formattedMessage })

            // viewer vinculado a vendedor: a filial 2, so do cadastro de colaborador, serve para ler e nao para agir
            linhas.list.clear()
            val employees = mock<EmployeesInfoService> { on { getSalesPersonCodeByEmployeeId(606) } doReturn 77 }
            val dois = mock<BussinessPlaceService> {
                on { getFilialBySalesPerson(77) } doReturn listOf(Branch(11, "RO"))
                on { getFilialByEmployee(606) } doReturn listOf(Branch(2, "Matriz"))
            }
            KeycloakUserMapper(properties, employees, rules, dois).toUser(claims("vendedor_viewer", "filial-2-matriz", "filial-11-ro"))
            assertTrue(linhas.list.single().formattedMessage.endsWith("colaborador=606 filiais=[2]"))

            // consulta que falhou nao diz nada sobre o cadastro
            linhas.list.clear()
            val fora = mock<BussinessPlaceService> { on { getFilialByEmployee(any()) } doThrow RuntimeException("SAP fora") }
            KeycloakUserMapper(properties, semVendedor(), rules, fora).toUser(claims("filial-18-rr"))
            assertTrue(linhas.list.none { it.formattedMessage.startsWith("Role de filial") })
        } finally {
            log.detachAppender(linhas)
        }
    }

    @Test
    fun `vendedor_viewer le pelas filiais do colaborador, mesmo vinculado a vendedor`() {
        val employees = mock<EmployeesInfoService> { on { getSalesPersonCodeByEmployeeId(606) } doReturn 77 }
        val places = mock<BussinessPlaceService> {
            on { getFilialBySalesPerson(77) } doReturn listOf(Branch(11, "RO"))
            on { getFilialByEmployee(606) } doReturn listOf(Branch(2, "Matriz"))
        }
        val vinculado = KeycloakUserMapper(properties, employees, rules, places).toUser(claims("vendedor_viewer", "filial-18-rr"))
        assertEquals(listOf(11), vinculado.bussinesPlace)
        assertEquals(setOf(2), vinculado.filiaisDeLeitura())
        val semVinculo = KeycloakUserMapper(properties, semVendedor(), rules, places).toUser(claims("vendedor_viewer"))
        assertEquals(setOf(2), semVinculo.filiaisDeLeitura())
        assertEquals(setOf<Int>(), KeycloakUserMapper(properties, employees, rules, places).toUser(claims()).filiaisDeLeitura())
    }

    @Test
    fun `falha no SAP nao derruba o login, que fica sem filial e com o aviso da falha`() {
        val places = mock<BussinessPlaceService> {
            on { getFilialByEmployee(any()) } doThrow RuntimeException("SAP fora")
        }
        val user = KeycloakUserMapper(properties, semVendedor(), rules, places).toUser(claims("filial-2-matriz"))

        assertEquals(listOf<Int>(), user.bussinesPlace)
        assertTrue(user.avisoFilial()!!.startsWith("Não foi possível consultar no SAP"), user.avisoFilial())
        assertEquals("Sem acesso. ${user.avisoFilial()}", user.recusaPorFilial("Sem acesso."))
    }

    @Test
    fun `falha ao buscar o vendedor vinculado nao cai nas filiais de colaborador`() {
        val employees = mock<EmployeesInfoService> {
            on { getSalesPersonCodeByEmployeeId(any()) } doThrow RuntimeException("SAP fora")
        }
        val places = mock<BussinessPlaceService>()
        val user = KeycloakUserMapper(properties, employees, rules, places).toUser(claims("filial-2-matriz"))

        assertEquals(listOf<Int>(), user.bussinesPlace)
        assertTrue(user.avisoFilial()!!.startsWith("Não foi possível consultar no SAP"), user.avisoFilial())
        assertEquals(listOf<Int>(), places.filiaisDoUsuario(user).map { it.BPLId }, "nem na lista de filiais da tela")
        verify(places, never()).getFilialByEmployee(any())
        verify(places, never()).getFilialBySalesPerson(any())
        // 606 e o colaborador: como codigo de vendedor mostraria a carteira de outra pessoa
        assertEquals("-2", user.vendedorDoRecorte())
        user.roles = listOf("cobranca")
        assertEquals(-2, user.codigoDoRecorte())
    }

    @Test
    fun `caches das filiais estao registrados com validade curta`() {
        // Cache nao registrado no SimpleCacheManager quebra a chamada em producao.
        val expiracoes = CacheConfigurationProperties(300).getCacheExpirations()
        listOf("getFilialBySalesPerson", "getFilialByEmployee")
            .flatMap { BussinessPlaceService::class.java.getMethod(it, Int::class.javaPrimitiveType)
                .getAnnotation(Cacheable::class.java).value.toList() }
            .forEach { assertEquals(5 * 60L, expiracoes[it], it) }
    }
}
