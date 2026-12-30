package br.andrew.sap.services.uzzipay

import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.mock.http.client.MockClientHttpResponse
import org.springframework.web.client.RestTemplate
import org.springframework.web.util.UriComponentsBuilder
import java.net.URI
import java.net.URLDecoder

/** The bank creates the reference: every stored one must reach it unchanged, and none may leave the parameter. */
class TransactionsPixServiceTest {
    private val enderecos = mutableListOf<URI>()
    private val rest = RestTemplate().also { r -> r.interceptors.add(ClientHttpRequestInterceptor { req, _, _ ->
        enderecos += req.uri
        MockClientHttpResponse("""{"txId":"ref","paid":false}""".toByteArray(), HttpStatus.OK).also { it.headers.contentType = MediaType.APPLICATION_JSON }
    }) }
    private val ambiente = UzziPayEnvrioment().apply { host = "https://pix.example.invalid" }
    private val config = mock<RestTemplateConfig>().also { whenever(it.uzziPayRestTemplate()).thenReturn(rest) }
    private val auth = mock<UzziPayAuthService>().also { whenever(it.getToken()).thenReturn("t") }
    private val service = TransactionsPixService(config, mock(), auth, ambiente)

    private fun endereco(referencia: String): URI { enderecos.clear(); service.getBy(referencia); return enderecos.single() }

    @ParameterizedTest
    @ValueSource(strings = ["ref-123", "1234567890", "7d9f3c1ab2e44f6f9b0c5d8e7a6f4b3c1d2", "3f2504e0-4f89-41d3-9a0c-0305e82c3301", "A_b.C~9"])
    fun `usual reference keeps the same address as before`(referencia: String) {
        val antes = UriComponentsBuilder.fromUriString("https://pix.example.invalid/gateway/v1/transactions")
            .queryParam("reference", referencia).build().toUri()
        assertEquals(antes, endereco(referencia))
    }

    @ParameterizedTest
    @ValueSource(strings = ["a+b/c==", "a b", "x&reference=other", "x#y", "@evil.example/../z?q=1", "100%25", "{id}", "ação", "\r\nHost: x"])
    fun `any other text is accepted, stays in the parameter and arrives unchanged`(referencia: String) {
        val uri = endereco(referencia)
        assertEquals("pix.example.invalid", uri.host)
        assertEquals("/gateway/v1/transactions", uri.rawPath)
        assertEquals(null, uri.rawFragment)
        assertEquals(1, uri.rawQuery.split("&").size)
        assertEquals(referencia, URLDecoder.decode(uri.rawQuery.removePrefix("reference="), Charsets.UTF_8))
    }
}
