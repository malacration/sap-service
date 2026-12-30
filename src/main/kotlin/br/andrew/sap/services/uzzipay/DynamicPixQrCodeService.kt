package br.andrew.sap.services.uzzipay

import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import br.andrew.sap.model.uzzipay.DataRetonroPixQrCode
import br.andrew.sap.model.uzzipay.RequestPixDueDate
import br.andrew.sap.model.uzzipay.RequestPixImmediate
import org.springframework.http.HttpStatusCode
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Service
class DynamicPixQrCodeService(val restTemplate: RestTemplate,
                              val envrioment: UzziPayEnvrioment,
                              val authService: UzziPayAuthService) {

    fun url() : String {
        return envrioment.host+"/gateway"+path()
    }
    fun path(): String {
        return "/v1/qr-codes/dynamic"
    }

    fun genereateFor(requestQrCode: RequestPixDueDate): DataRetonroPixQrCode {
        val conta = requestQrCode.getContaSelecioanda(envrioment.contas)
        val toSign = "post:${path()}?${requestQrCode.externalIdentifier},${requestQrCode.getAmount()}"
        val token = tokenParaGerarPix()
        val hash = getHash(conta.privateKey, toSign)
        return UzziPayClient.exchange(restTemplate, DataRetonroPixQrCode::class.java) {
            RequestEntity.post(url()+"/due-date")
                .header("Authorization", "Bearer $token")
                .header("Transaction-hash", hash)
                .body(requestQrCode)
        } ?: throw Exception("Nao retornou qr code")
    }

    fun genereateFor(requestQrCode: RequestPixImmediate): DataRetonroPixQrCode {
        val conta = requestQrCode.getContaSelecioanda(envrioment.contas)
        val toSign = "post:${path()}?${requestQrCode.externalIdentifier},${requestQrCode.getAmount()}"
        val token = tokenParaGerarPix()
        val hash = getHash(conta.privateKey, toSign)
        return UzziPayClient.exchange(restTemplate, DataRetonroPixQrCode::class.java) {
            RequestEntity.post(url()+"/immediate")
                .header("Authorization", "Bearer $token")
                .header("Transaction-hash", hash)
                .body(requestQrCode)
        } ?: throw Exception("Nao retornou qr code")
    }

    private fun tokenParaGerarPix(): String = try {
        authService.getToken()
    } catch (e: UzziPayTokenException) {
        throw UzziPayPixTokenException(e.status)
    }

    private fun getHash(privateKey : String, toSign  : String): String {
        val sb = StringBuilder()
        val hMacSHA256 = Mac.getInstance("HmacSHA256")
        hMacSHA256.init(SecretKeySpec(privateKey.toByteArray(), "HmacSHA256"))
        hMacSHA256.doFinal(toSign.toByteArray()).forEach { sb.append(String.format("%02X", it)) }
        return sb.toString()
    }
}

class UzziPayPixTokenException(
    val status: HttpStatusCode?,
    val verificandoPixAnterior: Boolean = false,
) : RuntimeException("Falha na autenticação da UzziPay para gerar PIX")
