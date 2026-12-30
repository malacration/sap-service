package br.andrew.sap.services.fiscal

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.configurations.CacheConfig
import br.andrew.sap.infrastructure.configurations.fiscal.BankPlusEnvrioment
import br.andrew.sap.model.bankplus.Boleto
import br.andrew.sap.model.bankplus.Empresa
import br.andrew.sap.model.sap.documents.Invoice
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate
import java.net.http.HttpClient
import java.time.Duration

@Service
class BankPlusService(val envrioment: BankPlusEnvrioment, val restTemplate: RestTemplate,
                      @Value("\${bankplus.timeout-leitura-segundos:60}") timeoutLeitura: Long = 60) {

    val url = envrioment.host

    // GETs com prazo, so para quem pede (comPrazo = true): o lote de NF-e, que baixa boleto de
    // ate 200 notas e nao pode ficar preso numa BankPlus pendurada - o RestTemplate compartilhado
    // nao tem timeout de leitura. Os outros fluxos seguem sem prazo DE PROPOSITO: a baixa de Pix
    // (AccountsReceivableService) lista os boletos para cancelar depois do pagamento e engole a
    // falha; desistir em 60s ali deixaria boleto ativo de parcela ja paga.
    private val leitura = RestTemplate(JacksonMappers.restTemplateConverters()).also {
        it.requestFactory = SimpleClientHttpRequestFactory().also { f ->
            f.setConnectTimeout(Duration.ofSeconds(10))
            f.setReadTimeout(Duration.ofSeconds(timeoutLeitura))
        }
        it.interceptors.addAll(restTemplate.interceptors)
    }

    // O cliente de leitura nao serve: o HttpURLConnection dele recusa PATCH.
    private val cancelamento = RestTemplate(JacksonMappers.restTemplateConverters()).also {
        it.requestFactory = JdkClientHttpRequestFactory(
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build()
        ).also { f -> f.setReadTimeout(Duration.ofSeconds(timeoutLeitura)) }
        it.interceptors.addAll(restTemplate.interceptors)
    }

    private val logger = LoggerFactory.getLogger(BankPlusService::class.java)
    private fun cliente(comPrazo: Boolean) = if (comPrazo) leitura else restTemplate

    fun getBoletosBy(
        idFilial : String,
        docEntry : String,
        tipoDocumento: OrigemBoletoEnum = OrigemBoletoEnum.notafiscal,
        comPrazo: Boolean = false
    ): List<Boleto> {
        val objType = object: ParameterizedTypeReference<List<Boleto>> () {}
        return getEmpresas(comPrazo)
            .filter { it.codigoDaFilial == idFilial }.flatMap {
                try {
                    cliente(comPrazo).exchange(RequestEntity
                        .get("$url/api/v2/${envrioment.base}/cobranca/${it.id}/${tipoDocumento}/$docEntry/boletos")
                        .header("Authorization",envrioment.token)
                        .build(), objType).body ?: listOf()
                } catch (t : HttpClientErrorException){
                    logger.error("Erro ao pegar boleto",t)
                    if(!t.responseBodyAsString.contains("Nenhum boleto encontrado"))
                        throw t
                    listOf()
                }
            }
    }
    fun getEmpresas(comPrazo: Boolean = false): List<Empresa> {
        val objType = object: ParameterizedTypeReference<List<Empresa>> () {}
        if(empresas.isEmpty()) {
            empresas = cliente(comPrazo).exchange(
                RequestEntity
                    .get("$url/api/v2/${envrioment.base}/cobranca/empresas")
                    .header("Authorization", envrioment.token)
                    .build(),objType)
                .body ?: throw Exception("Nao retornou nenhuma empresa")
        }
        return empresas;
    }

    // comPrazo: a ordem de carregamento segura uma trava durante a geracao; o adiantamento segue sem prazo.
    fun geraBoletos(idFilial : Int, entryId : Int, parcela : Int, tipoDocumento : OrigemBoletoEnum, comPrazo: Boolean = false): ByteArray {
        if (getEmpresas().none { it.codigoDaFilial == idFilial.toString() }) throw Exception("Filial nao encontrada")
        val endereco = "$url/api/v2/${envrioment.base}/cobranca/{filial}/{tipo}/{documento}/boletos?parcela={parcela}&impresso=S"
        return cliente(comPrazo).exchange(
            RequestEntity.post(endereco, idFilial, tipoDocumento.name, entryId, parcela)
                .header("Authorization", envrioment.token)
                .build(),ByteArray::class.java)
            .body ?: throw Exception("Nao retornou nenhuma empresa")
    }

    fun cancelarBoleto(boleto : Boleto, comPrazo: Boolean = false): Any? {
        if(boleto.id == null)
            throw Exception("Boleto nao possui id")
        return (if (comPrazo) cancelamento else restTemplate).exchange(
            RequestEntity
                .patch("$url/api/v2/${envrioment.base}/cobranca/boletos/${boleto.id}/cancelar")
                .header("Authorization", envrioment.token)
                .build(),Any::class.java).body
    }

    fun getBoletosBy(invoice: Invoice): List<Boleto> {
        return getBoletosBy(
            invoice.getBPL_IDAssignedToInvoice(),
            invoice.docEntry?.toString() ?: throw Exception("Doc Entry nao pode estar nulo"))
    }


    fun getPdf(id : String, comPrazo: Boolean = false): ByteArray? {
        return cliente(comPrazo).exchange(
            RequestEntity
                .get("$url/api/v2/${envrioment.base}/cobranca/boletos/${id}/pdf")
                .header("Authorization", envrioment.token)
                .build(),ByteArray::class.java).body
    }

    companion object{
        var empresas : List<Empresa> = listOf()
    }

}

enum class OrigemBoletoEnum{
    notafiscal,
    adiantamento,
    lcm
}
