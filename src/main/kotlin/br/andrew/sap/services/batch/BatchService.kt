package br.andrew.sap.services.batch

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.rastreio.CarimboPortal
import tools.jackson.databind.ObjectMapper
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.util.*


@Service
class BatchService(val rest : RestTemplate,
                   val env: SapEnvrioment,
                   val bpService: BusinessPartnersService,
                   val authService : AuthService
) {
    private val lineBreak = "\r\n"

    // Um mapper pro servico todo: getChangeSet roda por operacao, e criar ObjectMapper a cada
    // item joga fora o cache de serializer por tipo (faturar um carregamento monta dezenas).
    private val mapper = JacksonMappers.kotlin()

    fun path(): String {
        return "/b1s/v1/\$batch"
    }

    fun body(batchUUID : String, bathList: BatchList): ByteArray {
        return body(batchUUID, listOf(bathList))
    }

    fun body(batchUUID: String, batchGroups: List<BatchList>): ByteArray {
        val body = batchGroups
            .filter { it.isNotEmpty() }
            .map { getBatchGroup(batchUUID, it) }
            .fold(ByteArray(0)) { acc, byteArray ->
                acc + byteArray
            }
        val footer = "--batch_$batchUUID--"
        return body.plus(footer.toByteArray())
    }

    private fun getBatchGroup(batchUUID: String, batchList: BatchList): ByteArray {
        val changesetUUID = "changeset_" + UUID.randomUUID().toString()
        val header = (
            "--batch_$batchUUID$lineBreak" +
                "Content-Type: multipart/mixed;boundary=$changesetUUID$lineBreak$lineBreak"
            ).toByteArray()
        val content = batchList.mapIndexed { index, item ->
            getChangeSet(changesetUUID, item, index + 1).toByteArray()
        }.fold(ByteArray(0)) { acc, byteArray -> acc + byteArray }
        val footer = "--$changesetUUID--$lineBreak"
        return header.plus(content).plus(footer.toByteArray())
    }

    private fun getChangeSet(changeSetUUID : String, item : BatchItem, contentId : Int) : String{
        val temCorpo = item.method.temCorpo()
        // o usuario do portal entra aqui tambem: o batch nao passa pelo save/update do servico
        val json = if(temCorpo) corpoJson(CarimboPortal.carimbar(item.service.carimbo, item.payload,
            criacao = item.method == BatchMethod.POST, substituicao = item.method == BatchMethod.PUT)) else ""
        val batchId : BatchId? = if(item.payload is BatchId) item.payload as BatchId else null
        return getChangeSet(
            changeSetUUID,
            item.method.getHttp(item.service,batchId),
            json,
            contentId,
            temCorpo,
            item.headers,
        )
    }

    /**
     * Payload em texto ja e o JSON do corpo e vai como esta; serializar de novo mandaria um literal de string
     * ("{\"CardCode\":...}"), que o SAP recusa.
     */
    internal fun corpoJson(payload: Any): String = if (payload is String) payload else mapper.writeValueAsString(payload)

    private fun getChangeSet(
        changeSetUUID : String,
        http : String,
        json : String,
        contentId : Int,
        // Vem do metodo e nao mais do sufixo da URL: DELETE termina em ")" como o PATCH, entao
        // olhar a URL nao distinguia os dois.
        hasRequestBody : Boolean,
        headers : Map<String,String>,
    ): String {
        val requestHeaders = if (hasRequestBody)
            "Content-Type: application/json$lineBreak"
        else
            "Content-Length: 0$lineBreak"
        val headersDoItem = headers.entries.joinToString("") { "${it.key}: ${it.value}$lineBreak" }
        val requestBody = if (hasRequestBody) "$lineBreak$json$lineBreak" else lineBreak

        return "--$changeSetUUID$lineBreak" +
                "Content-Type: application/http$lineBreak"+
                "Content-Transfer-Encoding: binary$lineBreak" +
                "Content-ID: $contentId$lineBreak$lineBreak" +
                "$http HTTP/1.1$lineBreak" +
                requestHeaders +
                headersDoItem +
                requestBody
    }

    fun run(bathList: BatchList): List<BatchResponse> {
        return run(listOf(bathList))
    }

    fun run(batchGroups: List<BatchList>): List<BatchResponse> {
        val batchUUID = UUID.randomUUID().toString()
        val body = body(batchUUID, batchGroups)
        val retorno = authService.executeWithValidSession(env.getLogin()) { session ->
            val request = RequestEntity
                .post(env.host+this.path())
                .header("Content-Type","multipart/mixed;boundary=batch_$batchUUID")
                .header("OData-Version","4.0")
                .header("cookie", session.cookieHeader())
                .header("Content-Length",body.size.toString())
            rest.exchange(request.body(body), String::class.java).body
        }
        val resposta = BatchRespondeHandler().parseBatchResponse(retorno!!)
        val erros = resposta.filter { !it.success }
        erros.forEach { CarimboPortal.conferirRecusa(it.errorMessage ?: it.body) }
        if (erros.isNotEmpty())
            throw BatchRecusadoException(mensagemDeErro(erros, batchGroups.filter { it.isNotEmpty() }))
        return resposta
    }

    /**
     * O SAP devolve o Content-ID do item recusado, que e a posicao dele no changeset (1, 2, ...).
     * shortcut: o Content-ID recomeca em cada changeset e a resposta nao diz de qual veio, entao a
     * descricao so entra com um changeset so; com varios, a mensagem sai sem ela.
     */
    internal fun mensagemDeErro(erros: List<BatchResponse>, grupos: List<BatchList>): String {
        val itens = grupos.singleOrNull()?.toList()
        return erros.joinToString("\n") { response ->
            val erro = if ((response.errorMessage ?: "").contains("awaiting approval"))
                "documento está aguardando aprovação e não pode ser alterado"
            else
                response.errorMessage ?: response.body ?: "Erro ${response.statusCode}"
            //Sem Content-ID na resposta so da pra afirmar qual foi quando o lote tem um item so.
            val item = if (response.contentId == null) itens?.singleOrNull() else itens?.getOrNull(response.contentId - 1)
            val descricao = item?.descricao
            (descricao?.let { "$it: " } ?: "") + "${response.statusCode} - $erro"
        }
    }


}
