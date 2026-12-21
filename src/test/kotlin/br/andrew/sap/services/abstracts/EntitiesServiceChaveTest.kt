package br.andrew.sap.services.abstracts

import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestTemplate

class EntitiesServiceChaveTest {

    private class Servico(env: SapEnvrioment, rt: RestTemplate, auth: AuthService) : EntitiesService<Any>(env, rt, auth) {
        override fun path() = "/fake/Things"
    }

    private fun chave(id: String) = EntitiesService.chaveOData(id)

    @Test
    fun chaves() {
        assertEquals("123", chave("123"))
        assertEquals("'ABC'", chave("ABC"))
        assertEquals("'ABC'", chave("'ABC'"))
        assertEquals("'A''B'", chave("A'B"))
        assertEquals("'A''B'", chave("'A''B'"))
        assertEquals("'a%20b'", chave("a b"))
        assertEquals("'2147483648'", chave("2147483648"))
        assertEquals("00123", chave("00123"))
        assertEquals("%2B5", chave("+5"))
        assertEquals("'Code=''x'''", chave("Code='x'"))
        assertEquals("TableName='A''B',FieldID=1,N=2", EntitiesService.chaveComposta("TableName" to "A'B", "FieldID" to 1, "N" to 2L))
        assertThrows(IllegalArgumentException::class.java) { chave(" ") }
    }

    @Test
    fun injecaoNaoEscapaDoSegmento() {
        assertEquals("'1%29%2FOther%28''X'", chave("1)/Other('X"))
        assertEquals(false, chave("x?a#b/c").any { it in "?#/" })
    }

    @Test
    fun urlFinalNaoEhCodificadaDeNovo() {
        val auth = Mockito.mock(AuthService::class.java)
        Mockito.`when`(auth.executeWithValidSession<Any>(any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[1] as (Session) -> Any)(Session("s", "v", 30))
        }
        val rt = RestTemplate()
        val server = MockRestServiceServer.bindTo(rt).build()
        val servico = Servico(SapEnvrioment("https://host.test", "", "", ""), rt, auth)

        listOf(
            "10" to "(10)",
            "ABC" to "('ABC')",
            "A'B" to "('A''B')",
            "1)/Other('X" to "('1%29%2FOther%28''X')",
        ).forEach { (id, esperado) ->
            server.reset()
            server.expect(requestTo("https://host.test/fake/Things$esperado"))
                .andExpect(method(HttpMethod.PATCH))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))
            servico.update(mapOf("a" to 1), id)
            server.verify()
        }
    }

    private fun montar(): Pair<MockRestServiceServer, Servico> {
        val auth = Mockito.mock(AuthService::class.java)
        Mockito.`when`(auth.executeWithValidSession<Any>(any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[1] as (Session) -> Any)(Session("s", "v", 30))
        }
        val rt = RestTemplate()
        return MockRestServiceServer.bindTo(rt).build() to Servico(SapEnvrioment("https://host.test", "", "", ""), rt, auth)
    }

    @Test
    fun deleteComposto() {
        val (server, servico) = montar()
        server.expect(requestTo("https://host.test/fake/Things(TableName='A''B',FieldID=7)"))
            .andExpect(method(HttpMethod.DELETE))
            .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))
        servico.deleteChave("TableName" to "A'B", "FieldID" to 7)
        server.verify()
    }

    @Test
    fun updateIfMatchEnviaEtag() {
        val (server, servico) = montar()
        server.expect(requestTo("https://host.test/fake/Things(10)"))
            .andExpect(method(HttpMethod.PATCH))
            .andExpect(header("If-Match", "W/\"1\""))
            .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))
        servico.updateIfMatch(mapOf("a" to 1), "10", "W/\"1\"")
        server.verify()
    }
}
