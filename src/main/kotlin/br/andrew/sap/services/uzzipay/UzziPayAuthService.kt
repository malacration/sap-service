package br.andrew.sap.services.uzzipay

import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Service
import org.springframework.util.LinkedMultiValueMap
import java.time.Instant
import java.util.Date

@Service
class UzziPayAuthService(
    config: RestTemplateConfig,
    private val envrioment: UzziPayEnvrioment
) {
    private val restTemplate = config.uzziPayRestTemplate()
    private var token: String? = null
    private var expiresAt: Instant? = null

    fun getToken(): String {
        if (token == null || isExpired()) {
            refreshToken()
        }
        return token!!
    }

    private fun isExpired(): Boolean {
        val expiration = expiresAt ?: return false
        return Instant.now().isAfter(expiration.minusSeconds(30))
    }

    private fun refreshToken() {
        val form = LinkedMultiValueMap<String, String>()
        val grantType = envrioment.authGrantType?.takeIf { it.isNotBlank() }
            ?: throw Exception("uzzipay.authGrantType nao configurado")
        form.add("grant_type", grantType)

        envrioment.authClientId?.takeIf { it.isNotBlank() }?.let { form.add("client_id", it) }
        envrioment.authClientSecret?.takeIf { it.isNotBlank() }?.let { form.add("client_secret", it) }
        if (grantType == "password") {
            envrioment.authUsername?.takeIf { it.isNotBlank() }?.let { form.add("username", it) }
            envrioment.authPassword?.takeIf { it.isNotBlank() }?.let { form.add("password", it) }
        }
        envrioment.authScope?.takeIf { it.isNotBlank() }?.let { form.add("scope", it) }

        val response = try {
            UzziPayClient.exchange(restTemplate, UzziPayTokenResponse::class.java) {
                RequestEntity.post(envrioment.buildAuthUrl())
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
            }
        } catch (e: UzziPayHttpException) {
            throw UzziPayTokenException(e.status)
        } ?: throw UzziPayTokenException()
        token = response.tokenValue()
        expiresAt = response.expiresIn?.let { Instant.ofEpochMilli(Date().time + (it * 1000)) }
    }
}

class UzziPayTokenException(val status: HttpStatusCode? = null) : RuntimeException("Falha na autenticação da UzziPay")

data class UzziPayTokenResponse(
    @JsonProperty("access_token") val accessToken: String? = null,
    @JsonProperty("token") val token: String? = null,
    @JsonProperty("jwt") val jwt: String? = null,
    @JsonProperty("expires_in") val expiresIn: Long? = null
) {
    fun tokenValue(): String {
        return accessToken ?: token ?: jwt ?: throw UzziPayTokenException()
    }
}
