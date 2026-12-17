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
        val pedido = Pedido("C1", BigDecimal.ONE)
        assertSame(pedido, CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, pedido, criacao = true))
    }

    @Test
    fun `desligado ou servico sem carimbo nao mexe no corpo`() {
        logar()
        val pedido = Pedido("C1", BigDecimal.ONE)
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
        val pedido = Pedido("C1", BigDecimal.ONE)
        assertSame(pedido, CarimboPortal.carimbar(TipoCarimbo.DOCUMENTO, pedido, criacao = true))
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
