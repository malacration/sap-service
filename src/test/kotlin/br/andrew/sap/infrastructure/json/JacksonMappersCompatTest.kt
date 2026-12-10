package br.andrew.sap.infrastructure.json

import br.andrew.sap.infrastructure.configurations.HttpMessageConvertersConfig
import br.andrew.sap.infrastructure.configurations.JacksonTimeZoneConfig
import br.andrew.sap.model.sap.cadastro.BussinessPlace
import br.andrew.sap.model.sap.partner.BusinessPartner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.time.LocalDate

/**
 * Trava as camadas de compatibilidade com o Jackson 2 criadas na migracao para o Spring Boot 4.
 * Se algum destes testes quebrar, o JSON trocado com o front-sap ou com o SAP mudou.
 */
class JacksonMappersCompatTest {

    class Ordem {
        var zeta: String = "z"
        var alfa: String = "a"
    }

    data class ComData(val dia: LocalDate)

    private val filial = BussinessPlace().apply {
        BPLID = 3
        BPLName = "Matriz"
    }

    @Test
    fun `getter BPLID continua gerando Bplid e Bplname que o front-sap le`() {
        for (mapper in listOf(JacksonMappers.kotlin(), JacksonMappers.springHttpConverter().mapper)) {
            val json = mapper.readTree(mapper.writeValueAsString(filial))

            assertEquals(3, json.get("BPLID").asInt())
            assertEquals("Matriz", json.get("BPLName").asString())
            assertEquals(3, json.get("Bplid").asInt())
            assertEquals("Matriz", json.get("Bplname").asString())
        }
    }

    @Test
    fun `classe com construtor sem parametros nao passa pelo construtor de conveniencia`() {
        val parceiro = JacksonMappers.kotlin().readValue("""{"CardCode":"C001"}""", BusinessPartner::class.java)

        assertEquals("C001", parceiro.cardCode)
        assertNull(parceiro.cardName)
    }

    @Test
    fun `propriedades saem na ordem de declaracao, nao em ordem alfabetica`() {
        assertEquals("""{"zeta":"z","alfa":"a"}""", JacksonMappers.plain().writeValueAsString(Ordem()))
    }

    @Test
    fun `conversor do MVC escreve LocalDate como array, como o Spring 6 fazia`() {
        val mapper = JacksonMappers.springHttpConverter().mapper

        assertEquals("""{"dia":[2026,1,2]}""", mapper.writeValueAsString(ComData(LocalDate.of(2026, 1, 2))))
        assertEquals(ComData(LocalDate.of(2026, 1, 2)), mapper.readValue("""{"dia":"2026-01-02","extra":1}""", ComData::class.java))
    }

    @Test
    fun `RestTemplate usa o conversor com os defaults do Jackson 2`() {
        val conversor = JacksonMappers.restTemplateConverters().filterIsInstance<JacksonJsonHttpMessageConverter>().single()

        assertEquals("""{"dia":[2026,1,2]}""", conversor.mapper.writeValueAsString(ComData(LocalDate.of(2026, 1, 2))))
    }

    @Test
    fun `JsonMapper do Boot mantem os ajustes do Boot 3 e o conversor do Data REST usa ele`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration::class.java))
            .withUserConfiguration(JacksonTimeZoneConfig::class.java, HttpMessageConvertersConfig::class.java)
            .run { context ->
                val mapper = context.getBean(JsonMapper::class.java)

                assertEquals("""{"dia":"2026-01-02"}""", mapper.writeValueAsString(ComData(LocalDate.of(2026, 1, 2))))
                assertEquals("""{"zeta":"z","alfa":"a"}""", mapper.writeValueAsString(Ordem()))
                assertEquals("C001", mapper.readValue("""{"CardCode":"C001","Nada":1}""", BusinessPartner::class.java).cardCode)
                assertEquals(3, mapper.readTree(mapper.writeValueAsString(filial)).get("Bplid").asInt())

                val conversor = context.getBean(JacksonJsonHttpMessageConverter::class.java)
                assertSame(mapper, conversor.mapper)
                assertFalse(mapper.writeValueAsString(Ordem()).contains("\n"))
            }
    }

    @Test
    fun `leitura de JsonNode com a semantica do Jackson 2`() {
        val nodes = JsonNodeFactory.instance
        val objeto = JacksonMappers.plain().readTree("""{"a":null,"n":"12","x":"abc","b":true,"o":{}}""")

        assertEquals("null", objeto.get("a").asTextJackson2())
        assertEquals("", objeto.get("o").asTextJackson2())
        assertEquals("", objeto.path("nao-existe").asTextJackson2())
        assertEquals("12", objeto.get("n").asTextJackson2())
        assertEquals(12, objeto.get("n").asIntJackson2())
        assertEquals(0, objeto.get("x").asIntJackson2())
        assertEquals(1, objeto.get("b").asIntJackson2())
        assertEquals(0L, objeto.get("o").asLongJackson2())
        assertEquals(2.5, nodes.numberNode(2.5).asDoubleJackson2())
        assertEquals(7, nodes.numberNode(7.9).asIntJackson2())
        assertNull(nodes.numberNode(1).textValueJackson2())
        assertTrue(objeto.get("n").textValueJackson2() == "12")
    }
}
