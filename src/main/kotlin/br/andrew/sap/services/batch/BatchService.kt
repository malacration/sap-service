package br.andrew.sap.services.batch

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.rastreio.TipoCarimbo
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

    /** [semCarimbo] = nova tentativa depois de o SAP recusar os U_portal_*: nenhum vai no corpo. */
    fun body(batchUUID: String, batchGroups: List<BatchList>, semCarimbo: Boolean = false): ByteArray {
        val body = batchGroups
            .filter { it.isNotEmpty() }
            .map { getBatchGroup(batchUUID, it, semCarimbo) }
            .fold(ByteArray(0)) { acc, byteArray ->
                acc + byteArray
            }
        val footer = "--batch_$batchUUID--"
        return body.plus(footer.toByteArray())
    }

    private fun getBatchGroup(batchUUID: String, batchList: BatchList, semCarimbo: Boolean): ByteArray {
        val changesetUUID = "changeset_" + UUID.randomUUID().toString()
        val header = (
            "--batch_$batchUUID$lineBreak" +
                "Content-Type: multipart/mixed;boundary=$changesetUUID$lineBreak$lineBreak"
            ).toByteArray()
        val content = batchList.mapIndexed { index, item ->
            getChangeSet(changesetUUID, item, index + 1, semCarimbo).toByteArray()
        }.fold(ByteArray(0)) { acc, byteArray -> acc + byteArray }
        val footer = "--$changesetUUID--$lineBreak"
        return header.plus(content).plus(footer.toByteArray())
    }

    private fun getChangeSet(changeSetUUID : String, item : BatchItem, contentId : Int, semCarimbo: Boolean) : String{
        val temCorpo = item.method.temCorpo()
        // o usuario do portal entra aqui tambem: o batch nao passa pelo save/update do servico
        val json = if(!temCorpo) "" else if (semCarimbo) corpoJson(
            // The contract PUT replaces the complete UDO. Its typed model came from SAP, so retain its
            // original audit values; if this node cannot accept them, the whole changeset must fail.
            if (item.method == BatchMethod.PUT && item.service.carimbo == TipoCarimbo.CONTRATO && item.payload is Contrato)
                item.payload else CarimboPortal.semCampos(item.service.carimbo, item.payload))
            else corpoJson(CarimboPortal.carimbar(item.service.carimbo, item.payload,
                criacao = item.method == BatchMethod.POST, substituicao = item.method == BatchMethod.PUT))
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
        val (corpo, resposta) = enviar(batchGroups, semCarimbo = false)
        val erros = resposta.filter { !it.success }
        // nao pare no primeiro: conferirRecusa desliga o carimbo
        val recusouCarimbo = erros.map { CarimboPortal.conferirRecusa(it.errorMessage ?: it.body) }.any { it }
        // Um changeset so: a recusa desfez o changeset inteiro, nada foi gravado, e vai de novo sem os U_portal_*.
        // Com varios, outro changeset pode ter gravado e a resposta nao diz qual falhou: nao repete (o carimbo ja
        // esta desligado para a proxima tentativa).
        if (recusouCarimbo && batchGroups.count { it.isNotEmpty() } == 1 && corpo.toString(Charsets.UTF_8).contains("U_portal_")) {
            val (_, segunda) = enviar(batchGroups, semCarimbo = true)
            val errosSegunda = segunda.filter { !it.success }
            if (errosSegunda.isNotEmpty())
                throw BatchRecusadoException(mensagemDeErro(errosSegunda, batchGroups.filter { it.isNotEmpty() }))
            return segunda
        }
        if (erros.isNotEmpty())
            throw BatchRecusadoException(mensagemDeErro(erros, batchGroups.filter { it.isNotEmpty() }))
        return resposta
    }

    private fun enviar(batchGroups: List<BatchList>, semCarimbo: Boolean): Pair<ByteArray, List<BatchResponse>> {
        val batchUUID = UUID.randomUUID().toString()
        val body = body(batchUUID, batchGroups, semCarimbo)
        val retorno = authService.executeWithValidSession(env.getLogin()) { session ->
            val request = RequestEntity
                .post(env.host+this.path())
                .header("Content-Type","multipart/mixed;boundary=batch_$batchUUID")
                .header("OData-Version","4.0")
                .header("cookie", session.cookieHeader())
                .header("Content-Length",body.size.toString())
            rest.exchange(request.body(body), String::class.java).body
        }
        return body to BatchRespondeHandler().parseBatchResponse(retorno!!)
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
