package br.andrew.sap.services.relatorio

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.relatorio.RelatorioVisao
import br.andrew.sap.model.relatorio.RelatorioVisaoPreferencia
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.fiscal.NotaFiscalLoteCessionariaService
import br.andrew.sap.services.security.AuthService
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.net.URI
import java.net.URISyntaxException

/** O create bateu numa chave que ja existe (Code gravado por outra chamada). */
class RelatorioVisaoDuplicadaException(causa: Throwable) : RuntimeException(causa.message, causa)

/** Uma pagina de visoes sem o U_Config; `truncada` = existem mais linhas do que o teto pedido. */
data class Listagem(val itens: List<RelatorioVisao>, val truncada: Boolean = false)

/** Onde as visoes ficam. Separado do servico para a regra poder ser testada sem chamar o SAP. */
interface RelatorioVisaoRepositorio {
    /** Linha inteira (com U_Config) cujo Code e exatamente `code`; nulo se nao existe. */
    fun buscar(code: String): RelatorioVisao?

    /** Todas as visoes de um dono no relatorio (segue todas as paginas), SEM o U_Config. */
    fun listarDoDono(relatorio: String, dono: String): List<RelatorioVisao>

    /** Visoes publicas do relatorio, SEM o U_Config, ate `limite` linhas. */
    fun listarPublicas(relatorio: String, limite: Int): Listagem

    /** @throws RelatorioVisaoDuplicadaException quando o SAP recusa por chave repetida; o resto sobe como veio. */
    fun criar(entidade: RelatorioVisao)

    /** Grava so os campos enviados (PATCH parcial): quem edita uma coisa nao desfaz a alteracao de outra. */
    fun atualizar(code: String, campos: Map<String, Any?>)
    fun remover(code: String)
}

/** Visao padrao de cada usuario (uma linha por relatorio + dono). */
interface RelatorioVisaoPadraoRepositorio {
    fun buscar(code: String): RelatorioVisaoPreferencia?
    fun criar(entidade: RelatorioVisaoPreferencia)
    fun atualizar(code: String, campos: Map<String, Any?>)
    fun remover(code: String)
}

/** Literal de texto do OData: aspas simples dobradas. Todo valor que vem de fora entra no $filter por aqui. */
internal fun literalOData(valor: String): String = "'" + valor.replace("'", "''") + "'"

/** Chaves no $filter: so caracteres que nunca precisam de escape nem viram variavel de template na URL. */
private val SEGURO = Regex("^[A-Za-z0-9_.:@-]+$")

internal fun exigirSeguro(valor: String): String {
    require(SEGURO.matches(valor)) { "Valor invalido para filtro: $valor" }
    return valor
}

private const val LEGAIS_NA_URI = "-._~:/?#[]@!\$&'()*+,;=%"

/**
 * URI a partir de um texto que pode ja vir percent-encoded (o odata.nextLink do SAP) ou com caracteres crus (o filtro que montamos):
 * escapa so o que nao e legal e NUNCA reescapa o '%' (o RequestEntity.get(String) trata o texto como template e viraria %2520).
 */
internal fun uriSemReencode(texto: String): URI = try {
    URI(texto)
} catch (e: URISyntaxException) {
    URI(buildString {
        for (c in texto) {
            if (c.isLetterOrDigit() && c.code < 128 || c in LEGAIS_NA_URI) append(c)
            else c.toString().toByteArray(Charsets.UTF_8).forEach { append("%%%02X".format(it)) }
        }
    })
}

private fun portaDe(u: URI) = if (u.port != -1) u.port else if (u.scheme.equals("https", true)) 443 else 80

/**
 * Resolve o odata.nextLink contra a base do SAP configurada e SO aceita o que ficar no mesmo esquema, host e porta e dentro do caminho
 * da base: a pagina seguinte leva o cookie da sessao, entao um link de outra origem (ou ../ para fora de /b1s/v1/) nunca e seguido.
 * @throws IllegalStateException se o destino sair da base (a paginacao para; nenhuma requisicao e feita).
 */
internal fun resolverNextLink(base: URI, link: String): URI {
    val alvo = try {
        base.resolve(uriSemReencode(link)).normalize()
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: URISyntaxException) {
        null
    }
    val dentro = alvo != null && alvo.userInfo == null && alvo.scheme.equals(base.scheme, true) && alvo.host.equals(base.host, true) &&
        portaDe(alvo) == portaDe(base) && alvo.rawPath != null && alvo.rawPath.startsWith(base.rawPath)
    check(dentro) { "odata.nextLink fora do Service Layer configurado (${link.take(60)}...)" }
    return alvo!!
}

@Service
class RelatorioVisaoSapRepositorio(
    env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService,
) : EntitiesService<RelatorioVisao>(env, restTemplate, authService), RelatorioVisaoRepositorio {

    override fun path(): String = "/b1s/v1/REL_VISAO"

    override fun buscar(code: String): RelatorioVisao? =
        paginar("Code eq ${literalOData(exigirSeguro(code))}", select = null, limite = 2).itens.firstOrNull { it.Code == code }

    override fun listarDoDono(relatorio: String, dono: String): List<RelatorioVisao> =
        paginar("U_Relatorio eq ${literalOData(exigirSeguro(relatorio))} and U_Dono eq ${literalOData(exigirSeguro(dono))}", CAMPOS, MAX_DO_DONO).itens

    override fun listarPublicas(relatorio: String, limite: Int): Listagem =
        paginar("U_Relatorio eq ${literalOData(exigirSeguro(relatorio))} and U_Visib eq 'U'", CAMPOS, limite)

    /** Segue o odata.nextLink do SAP ate acabar ou ate `limite` linhas (nesse caso `truncada`). */
    private fun paginar(filtro: String, select: String?, limite: Int): Listagem {
        val itens = mutableListOf<RelatorioVisao>()
        var url = env.host + path() + "?" + (select?.let { "\$select=$it&" } ?: "") + "\$filter=$filtro&\$orderby=Code"
        var paginas = 0
        while (true) {
            val pagina = exchangeWithValidSession(OData::class.java) { session ->
                RequestEntity.get(uriSemReencode(url)).header("cookie", session.cookieHeader()).header("Prefer", "odata.maxpagesize=$TAMANHO_PAGINA").build()
            }.body ?: OData()
            itens += pagina.tryGetValues<RelatorioVisao>()
            val mais = pagina.hasNext()
            if (itens.size > limite || (itens.size == limite && mais)) return Listagem(itens.take(limite), truncada = itens.size > limite || mais)
            if (!mais) return Listagem(itens)
            if (++paginas >= MAX_PAGINAS) return Listagem(itens, truncada = true)
            url = resolverNextLink(URI(env.host + "/b1s/v1/"), pagina.nextLink()).toString()
        }
    }

    override fun criar(entidade: RelatorioVisao) {
        try {
            save(entidade)
        } catch (e: Exception) {
            if (NotaFiscalLoteCessionariaService.chaveRepetida(e)) throw RelatorioVisaoDuplicadaException(e)
            throw e
        }
    }

    override fun atualizar(code: String, campos: Map<String, Any?>) {
        update(campos, exigirSeguro(code))
    }

    override fun remover(code: String) {
        delete("'${exigirSeguro(code)}'")
    }

    companion object {
        const val CAMPOS = "Code,Name,U_Relatorio,U_Dono,U_DonoNome,U_Visib,U_CopiaDe,U_Versao,U_Alterado"
        const val TAMANHO_PAGINA = 200
        const val MAX_PAGINAS = 100
        const val MAX_DO_DONO = 5000
    }
}

@Service
class RelatorioVisaoPadraoSapRepositorio(
    env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService,
) : EntitiesService<RelatorioVisaoPreferencia>(env, restTemplate, authService), RelatorioVisaoPadraoRepositorio {

    override fun path(): String = "/b1s/v1/REL_VISAO_PREF"

    override fun buscar(code: String): RelatorioVisaoPreferencia? {
        val url = env.host + path() + "?\$filter=Code eq ${literalOData(exigirSeguro(code))}"
        val pagina = exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity.get(uriSemReencode(url)).header("cookie", session.cookieHeader()).build()
        }.body ?: OData()
        return pagina.tryGetValues<RelatorioVisaoPreferencia>().firstOrNull { it.Code == code }
    }

    override fun criar(entidade: RelatorioVisaoPreferencia) {
        try {
            save(entidade)
        } catch (e: Exception) {
            if (NotaFiscalLoteCessionariaService.chaveRepetida(e)) throw RelatorioVisaoDuplicadaException(e)
            throw e
        }
    }

    override fun atualizar(code: String, campos: Map<String, Any?>) {
        update(campos, exigirSeguro(code))
    }

    override fun remover(code: String) {
        delete("'${exigirSeguro(code)}'")
    }
}
