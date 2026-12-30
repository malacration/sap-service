package br.andrew.sap.infrastructure.security.keycloak

import com.sun.net.httpserver.HttpServer
import io.jsonwebtoken.ExpiredJwtException
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Jwks
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.net.InetSocketAddress
import java.security.interfaces.RSAPublicKey
import java.util.Date

/** Chaves do SSO fora do ar nao sao sessao vencida. */
class KeycloakJwtServiceTest {
    private val par = Jwts.SIG.RS256.keyPair().build()
    private val chaves = """{"keys":[${Jwks.UNSAFE_JSON(Jwks.builder().key(par.public as RSAPublicKey).id("k1").build())}]}"""
    private var status = 200
    private var leituras = 0
    private val servidor = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { t ->
            leituras++
            val corpo = (if (status == 200) chaves else "indisponivel").toByteArray()
            t.sendResponseHeaders(status, corpo.size.toLong()); t.responseBody.use { it.write(corpo) }
        }
        start()
    }
    private val service = KeycloakJwtService(mock<KeycloakProperties> {
        on { jwksUri() } doReturn "http://127.0.0.1:${servidor.address.port}/"
        on { issuer() } doReturn "sso"
    })

    @AfterEach fun parar() = servidor.stop(0)

    private fun token(validade: Long = 60_000) = Jwts.builder().header().keyId("k1").and().subject("fulano").issuer("sso")
        .expiration(Date(System.currentTimeMillis() + validade)).signWith(par.private).compact()

    @Test
    fun `sem as chaves a falha e do servico, e volta sozinha quando ele responde`() {
        status = 503
        assertThrows<ChavesSsoIndisponiveisException> { service.validate(token()) }
        status = 200
        assertEquals("fulano", service.validate(token()).subject)
    }

    @Test
    fun `token vencido continua sendo token vencido, mesmo com o SSO fora do ar`() {
        service.validate(token())
        status = 503
        assertThrows<ExpiredJwtException> { service.validate(token(-60_000)) }
        assertEquals(1, leituras)
    }
}
