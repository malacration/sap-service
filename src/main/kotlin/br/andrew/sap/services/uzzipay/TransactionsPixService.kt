package br.andrew.sap.services.uzzipay

import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.infrastructure.configurations.uzzipay.UzziPayEnvrioment
import br.andrew.sap.model.sap.cadastro.BussinessPlace
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.uzzipay.ContaUzziPayPix
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.services.cadastro.BussinessPlaceService
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Service
import org.springframework.web.util.UriUtils
import java.net.URI

@Service
class TransactionsPixService(config: RestTemplateConfig,
                             val bussinessPlaceService : BussinessPlaceService,
                             val authService: UzziPayAuthService,
                             val envrioment: UzziPayEnvrioment) {

    private val restTemplate = config.uzziPayRestTemplate()

    fun url() : String {
        return envrioment.host+"/gateway"+path()
    }
    fun path(): String {
        return "/v1/transactions"
    }

    fun getBy(id : String): Transaction {
        val token = authService.getToken()
        return UzziPayClient.exchange(restTemplate, Transaction::class.java) {
            // the bank creates the reference and documents no format: any text is accepted, but it never leaves the parameter
            val uri = URI.create(url() + "?reference=" + UriUtils.encode(id, Charsets.UTF_8))
            RequestEntity.get(uri).header("Authorization", "Bearer $token").build()
        } ?: throw Exception("Nao foi possivel encontrar a transaction")
    }

    fun getContaBy(document : Document) : ContaUzziPayPix{
        return envrioment
            .getContaBpId(document.getBPL_IDAssignedToInvoice().toIntOrNull() ?: throw Exception("Falha a converter para inteiro ID da filial"))
    }
}
