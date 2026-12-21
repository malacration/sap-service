package br.andrew.sap.services.abstracts

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.OrderBy
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.sistema.SapError
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.rastreio.RestauracaoAuditoriaPortal
import br.andrew.sap.services.rastreio.TipoCarimbo
import br.andrew.sap.services.security.AuthService
import org.springframework.data.domain.Pageable
import org.springframework.http.RequestEntity
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

open abstract class EntitiesService<T>(protected val env: SapEnvrioment,
                                  protected val restT: RestTemplate,
                                  protected val authService: AuthService) : EntitiesBase{
    /** Entidade que guarda o usuario do portal (U_portal_*) em toda gravacao; nulo = nao guarda. */
    open val carimbo : TipoCarimbo? = null

    override fun session() : Session {
        return authService.getToken(env.getLogin())
    }

    override fun getHost(): String {
        return env.host
    }

    override fun getRestTemplate(): RestTemplate {
        return restT
    }

    protected fun <R : Any> exchangeWithValidSession(
        responseType: Class<R>,
        requestBuilder: (Session) -> RequestEntity<*>
    ) = authService.executeWithValidSession(env.getLogin()) { session ->
        restT.exchange(requestBuilder(session), responseType)
    }

    /**
     * Envia o corpo com o usuario do portal (U_portal_*). Se o SAP recusar por causa desses campos (no do Service
     * Layer com metadado velho), a recusa prova que nada foi gravado: o carimbo desliga e o mesmo corpo vai de
     * novo sem eles, para a gravacao do usuario passar.
     */
    private fun <R> comCarimbo(entry: Any, criacao: Boolean, substituicao: Boolean = false, envio: (Any) -> R): R {
        val corpo = CarimboPortal.carimbar(carimbo, entry, criacao, substituicao)
        return try {
            envio(corpo)
        } catch (e: HttpClientErrorException) {
            if (carimbo == null || !CarimboPortal.conferirRecusa(e.responseBodyAsString)) throw e
            val limpo = CarimboPortal.semCampos(carimbo, corpo)
            if (limpo === corpo) throw e
            envio(limpo)
        }
    }

    open fun save(entry: T & Any) : OData {
        try{
            return comCarimbo(entry, criacao = true) { corpo ->
                exchangeWithValidSession(OData::class.java) { session ->
                    RequestEntity
                        .post(env.host+this.path())
                        .header("cookie", session.cookieHeader())
                        .body(corpo)
                }
            }.body!!
        }catch (t : HttpClientErrorException){
            throw t.getResponseBodyAs(SapError::class.java)?.getError(t,entry) ?: t
        }
    }

    /** Chave OData segura: numero passa, texto vira 'texto' (aspas dobradas) e tudo e codificado para nao escapar do segmento. */
    private fun uri(id: String, sufixo: String = ""): URI =
        URI.create(env.host + this.path() + "(" + chaveOData(id) + ")" + sufixo)

    fun update(entry : Any, id : String): OData?{
        return comCarimbo(entry, criacao = false) { corpo ->
            exchangeWithValidSession(OData::class.java) { session ->
                RequestEntity
                    .patch(uri(id))
                    .header("cookie", session.cookieHeader())
                    .body(corpo)
            }
        }.body
    }

    /** Le o registro e o ETag do Service Layer (null se o SAP nao mandar o header). */
    fun getByIdComEtag(id: Int, select: String? = null): Pair<OData, String?> {
        val resposta = exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .get(env.host+this.path()+"($id)"+(select?.let { "?\$select=$it" } ?: ""))
                .header("cookie", session.cookieHeader())
                .build()
        }
        return (resposta.body ?: OData()) to resposta.headers.eTag
    }

    /** O Service Layer conhece estes campos? Leitura de uma linha com $select; 400 = algum nao existe no metadado dele. */
    fun reconheceCampos(campos: List<String>): Boolean = try {
        exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .get(env.host+this.path()+"?\$select=${campos.joinToString(",")}&\$top=1")
                .header("cookie", session.cookieHeader())
                .build()
        }
        true
    } catch (e: HttpClientErrorException.BadRequest) {
        false
    }

    /**
     * PATCH condicional (If-Match = ETag lido antes). false = 412: o registro mudou depois da leitura (outra
     * instancia/usuario), nada foi gravado. Sem ETag grava sem condicao, como o update.
     */
    fun updateIfMatch(entry: Any, id: String, etag: String?): Boolean {
        return try {
            comCarimbo(entry, criacao = false) { corpo ->
                exchangeWithValidSession(OData::class.java) { session ->
                    val requisicao = RequestEntity
                        .patch(uri(id))
                        .header("cookie", session.cookieHeader())
                    if (etag != null) requisicao.header("If-Match", etag)
                    requisicao.body(corpo)
                }
            }
            true
        } catch (e: HttpClientErrorException) {
            if (e.statusCode.value() == 412) false else throw e
        }
    }

    /**
     * Igual ao update, mais o header B1S-ReplaceCollectionsOnPatch. Sem ele o Service Layer faz
     * MERGE da colecao filha pelo LineId: linha que fica de fora do array continua existindo no
     * SAP, e o PATCH responde 200 como se tivesse dado certo. Ou seja, nao da pra remover linha
     * por omissao sem esse header (ver RegiaoService.salvarComColecoesSubstituidas, onde isso foi
     * descoberto primeiro).
     */
    fun updateReplacingCollections(entry : Any, id : String): OData?{
        return comCarimbo(entry, criacao = false) { corpo ->
            exchangeWithValidSession(OData::class.java) { session ->
                RequestEntity
                    .patch(uri(id))
                    .header("cookie", session.cookieHeader())
                    .header("B1S-ReplaceCollectionsOnPatch", "true")
                    .body(corpo)
            }
        }.body
    }

    /** Restaura os U_portal_* que um PUT tipado omitiu (ver [put]); nulo = nao restaura. */
    protected open fun restauracaoAuditoria(): RestauracaoAuditoriaPortal? = null

    fun put(entry : Any, id : String): OData?{
        var enviado: Any = entry
        val resposta = comCarimbo(entry, criacao = false, substituicao = true) { corpo ->
            enviado = corpo
            exchangeWithValidSession(OData::class.java) { session ->
                RequestEntity
                    .put(uri(id))
                    .header("cookie", session.cookieHeader())
                    .body(corpo)
            }
        }.body
        // o PUT zera o campo omitido: o que o model trazia e nao foi volta depois, fora do resultado
        CarimboPortal.auditoriaOmitida(carimbo, entry, enviado).takeIf { it.isNotEmpty() }
            ?.let { restauracaoAuditoria()?.agendar(path(), id, it) }
        return resposta
    }

    fun cancel(id : String): OData? {
        return exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .post(uri(id, "/Cancel"))
                .header("cookie", session.cookieHeader())
                .build()
        }.body
    }

    open fun get(filter : Filter = Filter(), order : OrderBy = OrderBy(), page : Pageable = Pageable.ofSize(20)) : OData {
        val aditional = listOf(filter,order).filter { it.toString().isNotEmpty() }.joinToString("&","&")
        val skip = (page.pageNumber*page.pageSize).toString()+"&\$inlinecount=allpages"
        return exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .get(env.host+this.path()+"?\$skip=${skip}"+aditional)
                .header("cookie", session.cookieHeader())
                .header("Prefer",  "odata.maxpagesize=${page.pageSize}")
                .build()
        }.body ?: OData()
    }

    //Se nao for int adicionar aspas! Se ja existir aspas nao fazer nada.
    open fun getById(id : String) : OData {
        try{
            return exchangeWithValidSession(OData::class.java) { session ->
                RequestEntity
                    .get(uri(id))
                    .header("cookie", session.cookieHeader())
                    .build()
            }.body!!
        }catch (t : HttpClientErrorException){
            throw t.getResponseBodyAs(SapError::class.java)?.getError(t,id) ?: t
        }
    }

    open fun getById(id : Int) : OData {
        return getById(id.toString())
    }

    fun delete(id : String) : OData? = excluir(uri(id))

    private fun excluir(uri: URI) : OData? {
        return exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .delete(uri)
                .header("cookie", session.cookieHeader())
                .build()
        }.body
    }

    fun getBy(doc : DocEntry) : OData {
        return getById(doc.DocEntry ?: throw Exception("DocEntry não pode ser nulo"))
    }

    fun get(page : Pageable) : OData {
        return get(Filter(),OrderBy(),page)
    }

    fun get(order : OrderBy) : OData {
        return get(Filter(),order)
    }

    fun get(filter : Filter) : OData {
        return get(filter, OrderBy())
    }

    fun get(filter: Filter, page: Pageable): OData {
        return get(filter, OrderBy(), page)
    }

    fun <T> getAllNextBy(inicialOdata : OData, clazz: Class<T>) : List<T> {
        var odata = inicialOdata
        var content : MutableList<T> = mutableListOf()
        content.addAll(odata.tryGetValues(clazz))
        while (odata.hasNext()){
            odata = next(odata)
            content.addAll(odata.tryGetValues(clazz))
        }
        return content;
    }

    open fun next(odata : OData) : OData {
        return next(odata.nextLink())
    }

    open fun next(next : String) : OData {
        val regex = "/([^/]+)$".toRegex()
        val url = (env.host+this.path()).replace(regex,"/")+next
        return exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .get(URLDecoder.decode(url,"UTF-8"))
                .header("cookie", session.cookieHeader())
                .build()
        }.body!!
    }

    fun <T> getAll(clazz: Class<T>, filter: Filter = Filter()): List<T> {
        var content : MutableList<T> = mutableListOf()
        var odata : OData = get(filter)
        content.addAll(odata.tryGetValues(clazz))
        while (odata.hasNext()){
            odata = next(odata)
            content.addAll(odata.tryGetValues(clazz))
        }
        return content;
    }

    fun cru(body: String): OData {
        return exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .post(env.host+this.path())
                .header("cookie", session.cookieHeader())
                .body(body)
        }.body!!
    }

    fun cruUp(body: String, id : String): OData{
        return exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .patch(uri(id))
                .header("cookie", session.cookieHeader())
                .body(body)
        }.body!!
    }

    fun serviceCancel(payload : String) {
        exchangeWithValidSession(Void::class.java) { session ->
            RequestEntity
                .post(env.host+this.path()+"Service_Cancel")
                .header("cookie", session.cookieHeader())
                .body(payload)
        }
    }

    fun crossJoin(entidades : List<Entidade>, filter : Filter = Filter(),
                  order : OrderBy = OrderBy(), page : Pageable = Pageable.ofSize(20)): OData {
        var crossjoin = "/b1s/v1/\$crossjoin(${entidades.joinToString(",") { it.entidadeNome }})"
        var expand = "\$expand=${entidades.filter { it.selectPropriedades }.joinToString(",") { it.getExpand() }}";

        //TODO adicionar order by
        val filter = listOf(filter).filter { it.toString().isNotEmpty() }.joinToString("&").replace("\$filter=","\$filter=(")+")"
        val skip = (page.pageNumber*page.pageSize).toString()+"&\$inlinecount=allpages"
        var path = "${crossjoin}?${expand}&$filter"

        var groupBy = ""
        var aggregation = ""

        //TODO precisa terminar esse agreggation
        if(entidades.any{ it.aggregation }){
            aggregation = "aggregate(AR_CONTRATO_FUTURO/AR_CF_LINHACollection((U_quantity add 10) with sum as qtdSoma))"
            groupBy = "groupby((${entidades.filter { !it.aggregation }.joinToString(",") { it.getExpandGroupBy() }}),$aggregation)"
            val newFilter = filter.replace("\$filter=","filter(")+")"
            path = "${crossjoin}?\$apply=$newFilter/$groupBy&"+order.toString()
            throw Exception("agregação ainda nao é suportada")
        }
        return exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .get(env.host+path+"&\$skip=${skip}")
                .header("cookie", session.cookieHeader())
                .header("Prefer",  "odata.maxpagesize=${page.pageSize}")
                .build()
        }.body ?: OData()
    }

    companion object {
        private fun codifica(chave: String) = URLEncoder.encode(chave, "UTF-8").replace("+", "%20")
            .replace("%27", "'").replace("%3D", "=").replace("%2C", ",")

        private fun literal(texto: String) = "'" + texto.replace("'", "''") + "'"

        /** Chave de entidade OData: 12 | 'ABC' | ABC | 'A''B'. Numero (cabe em Int) passa cru; o resto vira literal escapado. */
        fun chaveOData(id: String): String {
            require(id.isNotBlank()) { "id nao pode ser vazio" }
            val chave = when {
                id.toIntOrNull() != null -> id
                id.length > 1 && id.startsWith("'") && id.endsWith("'") -> literal(id.substring(1, id.length - 1).replace("''", "'"))
                else -> literal(id)
            }
            return codifica(chave)
        }

        /** Chave composta tipada: nomes vem do codigo; Int/Long cru, o resto literal escapado. */
        fun chaveComposta(vararg partes: Pair<String, Any>): String = partes.joinToString(",") { (campo, valor) ->
            campo + "=" + codifica(if (valor is Int || valor is Long) valor.toString() else literal(valor.toString()))
        }
    }

    fun deleteChave(vararg partes: Pair<String, Any>): OData? = excluir(URI.create(env.host + this.path() + "(" + chaveComposta(*partes) + ")"))
}
