package br.andrew.sap.controllers.handler

import br.andrew.sap.services.uzzipay.UzziPayClient
import br.andrew.sap.services.uzzipay.UzziPayHttpException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.web.client.RestTemplate

class UzziPayErrorCauseTranslatorTest {

    @Test
    fun traduzErroDeEmailDaUzzipay() {
        assertEquals("E-mail do cliente invalido para gerar Pix na Uzzipay.", causaDaRecusa("""
            {
              "code":"BadRequest",
              "errors":[
                {
                  "field":"email",
                  "code":"Email",
                  "description":"'Email' is not a valid email address."
                }
              ],
              "traceId":"0HNNHE09LTMH7:00000003",
              "message":"Dados invalidos"
            }
        """.trimIndent()))
    }

    @Test
    fun retornaMensagemConhecidaDeValorInvalido() {
        assertEquals("Dados invalidos: Amount must be greater than zero.", causaDaRecusa("""
            {
              "errors":[{"field":"amount","description":"Amount must be greater than zero."}],
              "message":"Dados invalidos"
            }
        """.trimIndent()))
    }

    @Test
    fun naoRepassaTextoDesconhecidoDaUzzipay() {
        assertEquals(null, causaDaRecusa("""{"errors":[{"field":"x","description":"Bearer token-de-teste"}],"message":"token-de-teste"}"""))
    }

    private fun causaDaRecusa(body: String): String? {
        val url = "https://pix.example.invalid/qr"
        val rest = RestTemplate()
        MockRestServiceServer.bindTo(rest).build().expect(requestTo(url))
            .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(body))
        val erro = assertThrows<UzziPayHttpException> {
            UzziPayClient.exchange(rest, String::class.java) { RequestEntity.get(url).build() }
        }
        return UzziPayErrorCauseTranslator.causeBy(erro)
    }
}
