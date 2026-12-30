package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import com.fasterxml.jackson.annotation.JsonProperty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.security.core.context.SecurityContextHolder
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class CarimboPortalTest {
    private val leitor = JacksonMappers.kotlin()

    private val vendedor = User("45", "Fulano de Tal", UserOriginEnum.SalePerson, "12345678900",
        emailAddress = "12345678900", bussinesPlace = listOf(2), roles = listOf("vendedor")).also {
        it.employeeId = 123; it.salesPersonCode = 45
    }

    class Pedido(@JsonProperty("CardCode") val CardCode: String, @JsonProperty("DocTotal") val DocTotal: BigDecimal,
                 @JsonProperty("U_portal_criado_por") val U_portal_criado_por: String? = null)

    @BeforeEach
    fun antes() {
        CarimboPortal.resolver = { IdentidadePortal.doLogin(it).copy(email = "fulano@empresa.com.br") }
        CarimboPortal.zona = ZoneId.of("America/Porto_Velho")
        // 2026-12-17 15:30:00 UTC = 11:30:00 em Porto Velho (UTC-4)
        CarimboPortal.clock = Clock.fixed(Instant.parse("2026-12-17T15:30:00Z"), ZoneId.of("UTC"))
        TipoCarimbo.entries.forEach { CarimboPortal.ativar(it) }
    }

    @AfterEach
    fun depois() {
        TipoCarimbo.entries.forEach { CarimboPortal.desativar(it) }
        CarimboPortal.resolver = IdentidadePortal::doLogin
        CarimboPortal.clock = Clock.systemUTC()
        SecurityContextHolder.clearContext()
    }

    private fun logar(user: User = vendedor) { SecurityContextHolder.getContext().authentication = user }

    private fun json(corpo: Any): JsonNode = if (corpo is String) leitor.readTree(corpo) else leitor.valueToTree(corpo)

    @Test
    fun `criacao grava criado e alterado com hora do negocio e sobrescreve o valor do cliente`() {
        logar()
        val resultado = CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, Pedido("C1", BigDecimal("100.00"), "forjado"), criacao = true)
        // o mesmo mapper do RestTemplate que fala com o Service Layer
        val texto = JacksonMappers.springDefaults(JacksonMappers.jackson2Builder()).build().writeValueAsString(resultado)
        assertTrue(texto.contains("\"DocTotal\":100.00"), "BigDecimal nao perde a escala: $texto")
        val corpo = json(resultado)
        assertEquals("12345678900", corpo["U_portal_criado_por"].asText())
        assertEquals("E123/V45", corpo["U_portal_criado_sap"].asText())
        assertEquals("fulano@empresa.com.br", corpo["U_portal_criado_email"].asText())
        assertEquals("2026-12-17T11:30:00", corpo["U_portal_criado_em"].asText())
        assertEquals("12345678900", corpo["U_portal_alterado_por"].asText())
        assertEquals("2026-12-17T11:30:00", corpo["U_portal_alterado_em"].asText())
        assertEquals("C1", corpo["CardCode"].asText())
    }

    @Test
    fun `hoje e o dia do negocio, tambem depois das 20h, quando no UTC ja e amanha`() {
        CarimboPortal.clock = Clock.fixed(Instant.parse("2026-12-18T01:00:00Z"), ZoneId.of("UTC"))
        assertEquals("2026-12-17", CarimboPortal.hoje().toString())
        assertEquals("2026-12-17", br.andrew.sap.model.self.vendafutura.Contrato(1, "C1", mutableListOf(), 1, "Cliente", 1).U_dataCriacao)
        CarimboPortal.zona = ZoneId.of("UTC")
        assertEquals("2026-12-18", CarimboPortal.hoje().toString())
        CarimboPortal.zona = ZoneId.of("America/Porto_Velho")
    }

    @Test
    fun `alteracao grava so o alterado, e e-mail desconhecido vai nulo para nao ficar o do anterior`() {
        CarimboPortal.resolver = IdentidadePortal::doLogin
        logar()
        val corpo = json(CarimboPortal.carimbar(TipoCarimbo.CONTRATO, """{"U_status":"cancelado"}""", criacao = false))
        assertEquals("cancelado", corpo["U_status"].asText())
        assertFalse(corpo.has("U_portal_criado_por"))
        assertEquals("12345678900", corpo["U_portal_alterado_por"].asText())
        assertTrue(corpo["U_portal_alterado_email"].isNull)
    }

    @Test
    fun `sem usuario logado (schedule) o corpo segue igual`() {
        val pedido = mapOf("CardCode" to "C1", "DocTotal" to BigDecimal.ONE)
        assertSame(pedido, CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, pedido, criacao = true))
    }

    @Test
    fun `desligado ou servico sem carimbo nao mexe no corpo`() {
        logar()
        val pedido = mapOf("CardCode" to "C1", "DocTotal" to BigDecimal.ONE)
        assertSame(pedido, CarimboPortal.carimbar(null, pedido, criacao = true))
        CarimboPortal.desativar(TipoCarimbo.DOCUMENTO)
        assertSame(pedido, CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, pedido, criacao = true))
        assertTrue(json(CarimboPortal.carimbar(TipoCarimbo.CONTRATO, pedido, criacao = true)).has("U_portal_criado_por"))
    }

    @Test
    fun `comCriador grava o criador informado e o logado como ultimo a alterar`() {
        logar()
        val pedinte = IdentidadePortal("Beltrano", "beltrano@empresa.com.br", empId = 9, email = "beltrano@empresa.com.br")
        val corpo = CarimboPortal.comCriador(pedinte) {
            json(CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, Pedido("C1", BigDecimal.ONE), criacao = true))
        }
        assertEquals("beltrano@empresa.com.br", corpo["U_portal_criado_por"].asText())
        assertEquals("E9", corpo["U_portal_criado_sap"].asText())
        assertEquals("12345678900", corpo["U_portal_alterado_por"].asText())
        // fora do bloco volta ao normal
        assertEquals("12345678900", json(CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, Pedido("C1", BigDecimal.ONE), true))["U_portal_criado_por"].asText())
    }

    @Test
    fun `schedule sem usuario usa o criador para os dois lados`() {
        val criador = IdentidadePortal("Beltrano", "beltrano", slpCode = 7)
        val corpo = CarimboPortal.comCriador(criador) {
            json(CarimboPortal.carimbar(TipoCarimbo.CONTRATO, Pedido("C1", BigDecimal.ONE), criacao = true))
        }
        assertEquals("beltrano", corpo["U_portal_criado_por"].asText())
        assertEquals("beltrano", corpo["U_portal_alterado_por"].asText())
        assertEquals("V7", corpo["U_portal_alterado_sap"].asText())
    }

    @Test
    fun `falha ao identificar o usuario nao derruba a gravacao`() {
        CarimboPortal.resolver = { throw IllegalStateException("SAP fora") }
        logar()
        val pedido = mapOf("CardCode" to "C1", "DocTotal" to BigDecimal.ONE)
        assertSame(pedido, CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, pedido, criacao = true))
    }

    private val forjado = linkedMapOf<String, Any?>("CardCode" to "C1",
        "U_portal_criado_por" to "forjado", "U_portal_criado_sap" to "E1", "U_portal_criado_email" to "x@forjado.com",
        "U_portal_criado_em" to "2020-01-01T00:00:00", "U_portal_alterado_por" to "forjado",
        "U_portal_alterado_sap" to "E1", "U_portal_alterado_email" to "x@forjado.com", "U_portal_alterado_em" to "2020-01-01T00:00:00")
    private val forjadoTexto = leitor.writeValueAsString(forjado)

    private fun valores(corpo: Any): Map<String, String?> = json(corpo).properties()
        .filter { it.key.startsWith("U_portal_") }.associate { it.key to it.value.takeUnless { v -> v.isNull }?.asText() }

    @Test
    fun `campos do cliente em Map ou texto nunca passam - criacao e alteracao, ligado, desligado e sem usuario`() {
        // identidade sem e-mail nem codigo SAP: o nulo do servidor nao pode deixar o valor do cliente
        CarimboPortal.resolver = { IdentidadePortal("Fulano", "fulano") }
        logar()
        listOf<Any>(forjado, forjadoTexto).forEach { corpo ->
            val criado = valores(CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, corpo, criacao = true))
            assertEquals(mapOf("U_portal_criado_por" to "fulano", "U_portal_criado_em" to "2026-12-17T11:30:00",
                "U_portal_alterado_por" to "fulano", "U_portal_alterado_em" to "2026-12-17T11:30:00"), criado)
            val alterado = valores(CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, corpo, criacao = false))
            assertEquals(mapOf("U_portal_alterado_por" to "fulano", "U_portal_alterado_sap" to null,
                "U_portal_alterado_email" to null, "U_portal_alterado_em" to "2026-12-17T11:30:00"), alterado)
            // PUT de Map ou texto tambem e do cliente
            assertFalse(valores(CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, corpo, criacao = false, substituicao = true))
                .containsKey("U_portal_criado_por"))
        }
        SecurityContextHolder.clearContext()
        listOf<Any>(forjado, forjadoTexto).forEach { corpo ->
            listOf(true, false).forEach { criacao ->
                val semUsuario = CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, corpo, criacao)
                assertTrue(valores(semUsuario).isEmpty(), "schedule: $semUsuario")
                assertEquals("C1", json(semUsuario)["CardCode"].asText())
            }
        }
        logar()
        CarimboPortal.desativar(TipoCarimbo.DOCUMENTO)
        listOf<Any>(forjado, forjadoTexto).forEach { corpo ->
            assertTrue(valores(CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, corpo, criacao = true)).isEmpty())
            assertTrue(valores(CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, corpo, criacao = false)).isEmpty())
        }
        assertTrue(json(CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, Pedido("C1", BigDecimal.ONE, "forjado"), true))
            .properties().none { it.key.startsWith("U_portal_") })
    }

    @Test
    fun `PUT do contrato lido do SAP mantem o criador e so troca o alterado quando carimba`() {
        val contrato = leitor.readValue("""{"U_orderDocEntry":1,"U_cardCode":"C1","AR_CF_LINHACollection":[],"U_vendedor":7,
            |"U_cardName":"X","U_filial":2,"U_portal_criado_por":"criador","U_portal_criado_sap":"V7",
            |"U_portal_alterado_por":"anterior","U_portal_alterado_em":"2026-12-01T08:00:00"}""".trimMargin(), Contrato::class.java)
        logar()
        val carimbado = valores(CarimboPortal.carimbar(TipoCarimbo.CONTRATO, contrato, criacao = false, substituicao = true))
        assertEquals("criador", carimbado["U_portal_criado_por"])
        assertEquals("V7", carimbado["U_portal_criado_sap"])
        assertEquals("12345678900", carimbado["U_portal_alterado_por"])
        assertEquals("2026-12-17T11:30:00", carimbado["U_portal_alterado_em"])
        // desligado: campos desconhecidos nao voltam a bloquear o PUT.
        CarimboPortal.desativar(TipoCarimbo.CONTRATO)
        assertTrue(valores(CarimboPortal.carimbar(TipoCarimbo.CONTRATO, contrato, criacao = false, substituicao = true)).isEmpty())
        // PATCH com o mesmo model nao leva o criador
        CarimboPortal.ativar(TipoCarimbo.CONTRATO)
        assertFalse(valores(CarimboPortal.carimbar(TipoCarimbo.CONTRATO, contrato, criacao = false)).containsKey("U_portal_criado_por"))
    }

    @Test
    fun `semCampos tira todos os U_portal e devolve o proprio corpo quando nao ha nenhum`() {
        assertTrue(valores(CarimboPortal.semCampos(TipoCarimbo.DOCUMENTO, forjado)).isEmpty())
        assertEquals("C1", json(CarimboPortal.semCampos(TipoCarimbo.DOCUMENTO, forjadoTexto))["CardCode"].asText())
        val limpo = mapOf("CardCode" to "C1")
        assertSame(limpo, CarimboPortal.semCampos(TipoCarimbo.DOCUMENTO, limpo))
        assertSame(forjado, CarimboPortal.semCampos(null, forjado))
    }

    @Test
    fun `nenhum controller recebe Contrato do navegador - o PUT confia no criador do model`() {
        val scanner = org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider(false)
        scanner.addIncludeFilter(org.springframework.core.type.filter.AnnotationTypeFilter(
            org.springframework.web.bind.annotation.RestController::class.java))
        val controllers = scanner.findCandidateComponents("br.andrew.sap").map { Class.forName(it.beanClassName) }
        assertTrue(controllers.size > 20, "achou ${controllers.size} controllers")
        val recebem = controllers.flatMap { c -> c.declaredMethods.toList() }.filter { m ->
            m.parameters.any { p ->
                p.isAnnotationPresent(org.springframework.web.bind.annotation.RequestBody::class.java) &&
                    (p.type == Contrato::class.java || p.parameterizedType.typeName.contains(Contrato::class.java.name))
            }
        }
        assertTrue(recebem.isEmpty(), recebem.joinToString())
    }

    @Test
    fun `recusa do SAP pelos campos do rastreio desliga tudo, outra recusa nao`() {
        CarimboPortal.conferirRecusa("""{"error":{"message":"Invalid property: Quantity"}}""")
        assertTrue(CarimboPortal.ativo(TipoCarimbo.DOCUMENTO))
        CarimboPortal.conferirRecusa("""{"error":{"message":"Property 'U_portal_criado_por' of 'Document' is invalid"}}""")
        assertFalse(CarimboPortal.ativo(TipoCarimbo.DOCUMENTO))
        assertFalse(CarimboPortal.ativo(TipoCarimbo.CONTRATO))
    }

    @Test
    fun `documento retido guarda quem pediu sem reescrever o resto do json`() {
        val original = """{"CardCode":"C1","DocTotal":100.00}"""
        val guardado = CarimboPortal.guardarCriador(original, IdentidadePortal("Fulano", "12345678900", 123, 45, "f@empresa.com.br"))
        assertTrue(guardado.endsWith(""""CardCode":"C1","DocTotal":100.00}"""), guardado)
        val campos = leitor.readValue(guardado, CamposPortal::class.java)
        assertEquals("12345678900", campos.criadoPor)
        assertEquals("E123/V45", campos.criadoSap)
        assertEquals("f@empresa.com.br", campos.criadoEmail)
        assertEquals("{}", CarimboPortal.guardarCriador("{}", null))
        assertEquals("""{"U_portal_criado_por":"x"}""", CarimboPortal.guardarCriador("{}", IdentidadePortal("x", "x")))
        assertEquals("nao e json", CarimboPortal.guardarCriador("nao e json", IdentidadePortal("x", "x")))
    }

    @Test
    fun `contrato le os campos do SAP, mantem no PUT e tira o usuario da resposta`() {
        val contrato = leitor.readValue("""{"U_orderDocEntry":1,"U_cardCode":"C1","AR_CF_LINHACollection":[],"U_vendedor":7,
            |"U_cardName":"X","U_filial":2,"U_portal_criado_por":"12345678900","U_portal_criado_email":"f@empresa.com.br",
            |"U_portal_alterado_por":"outro"}""".trimMargin(), Contrato::class.java)
        val paraSap = json(contrato)
        assertEquals("12345678900", paraSap["U_portal_criado_por"].asText())
        assertEquals("f@empresa.com.br", paraSap["U_portal_criado_email"].asText())
        val resposta = json(contrato.semUsuarioPortal())
        assertFalse(resposta.has("U_portal_criado_por"))
        assertFalse(resposta.has("U_portal_alterado_por"))
        assertEquals("f@empresa.com.br", resposta["U_portal_criado_email"].asText())
        assertNull(Contrato(1, "C1", mutableListOf(Item("A", "", 1.0, 1.0, 1.0, 0.0, 0.0, "SC")), 7, "X", 2).U_portal_criado_por)
    }
}
