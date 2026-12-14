package br.andrew.sap.odbc

import br.andrew.sap.services.odbc.OdbcClient
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.restclient.RestTemplateBuilder
import java.net.InetSocketAddress

/**
 * O sap-odbc devolve null para coluna sem valor (ex.: deposito sem nome de filial). No Jackson 3 o mapper do Boot
 * recusava esse null dentro de `rows` ("Invalid null value ... QueryResponse[rows]...[BPLName]") e a tela mostrava
 * "Nao foi possivel consultar os dados". Passa por um servidor HTTP real para exercitar o mesmo RestTemplate do OdbcClient.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OdbcClientCelulaNulaTest {

    private lateinit var servidor: HttpServer
    private lateinit var client: OdbcClient

    @BeforeAll
    fun subir() {
        servidor = HttpServer.create(InetSocketAddress(0), 0)
        servidor.createContext("/api/v1/query") { troca ->
            val bytes = CORPO.toByteArray()
            troca.responseHeaders.add("Content-Type", "application/json")
            troca.sendResponseHeaders(200, bytes.size.toLong())
            troca.responseBody.use { it.write(bytes) }
        }
        servidor.start()
        client = OdbcClient(RestTemplateBuilder(), "http://localhost:${servidor.address.port}", "k", 30)
    }

    @AfterAll
    fun derrubar() = servidor.stop(0)

    @Test
    fun `celula nula, numero, texto e booleano chegam em rows sem erro`() {
        val r = client.consultar("SELECT 1 FROM T", mapOf(), 10)
        assertEquals(2, r.rows.size)
        val primeira = r.rows[0]
        assertTrue(primeira.containsKey("BPLName"), "a chave com valor nulo tem de existir")
        assertNull(primeira["BPLName"])
        assertEquals("01", primeira["WhsCode"])
        assertEquals(12, primeira["Qtd"])
        assertEquals(1.5, primeira["Preco"])
        assertEquals(true, primeira["Ativo"])
        assertNull(r.rows[1]["Qtd"])
        assertEquals("Filial A", r.rows[1]["BPLName"])
    }

    companion object {
        private const val CORPO = """{"columns":[{"name":"BPLName","type":"NVARCHAR","nullable":true}],"rows":[
            {"BPLName":null,"WhsCode":"01","Qtd":12,"Preco":1.5,"Ativo":true},
            {"BPLName":"Filial A","WhsCode":"02","Qtd":null,"Preco":2,"Ativo":false}],
            "rowCount":2,"truncated":false,"elapsedMs":5}"""
    }
}
