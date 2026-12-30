package br.andrew.sap.odbc

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.services.odbc.OdbcClient
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.restclient.RestTemplateBuilder
import java.net.InetSocketAddress

/** O limite vai no pedido, e e o sap-odbc que cancela a consulta: desistir so deste lado deixaria a conexao do pool presa. */
class OdbcClientLimiteTest {
    @Test
    fun `consultarAte manda o limite dele, e nunca mais que o padrao`() {
        val limites = mutableListOf<Int>()
        val servidor = HttpServer.create(InetSocketAddress(0), 0)
        servidor.createContext("/api/v1/query") { troca ->
            limites += JacksonMappers.plain().readTree(troca.requestBody.readAllBytes()).get("timeoutSeconds").asInt()
            val bytes = """{"columns":[],"rows":[]}""".toByteArray()
            troca.responseHeaders.add("Content-Type", "application/json")
            troca.sendResponseHeaders(200, bytes.size.toLong())
            troca.responseBody.use { it.write(bytes) }
        }
        servidor.start()
        try {
            val client = OdbcClient(RestTemplateBuilder(), "http://localhost:${servidor.address.port}", "k", 30)
            client.consultar("SELECT 1 FROM T", mapOf(), 10)
            listOf(2, 0, 99).forEach { client.consultarAte(it, "SELECT 1 FROM T", mapOf(), 10) }
        } finally { servidor.stop(0) }
        assertEquals(listOf(30, 2, 1, 30), limites)
    }
}
