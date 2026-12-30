package br.andrew.sap.services.abstracts

import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter

/** Busca por texto em que a tela manda, no mesmo campo, o termo digitado ou o link de "mais resultados" ([LinkPagina]). */
class PaginaBusca private constructor(private val view: String, private val parametro: String, termo: String, private val pular: Int) {
    // vira "_", que no LIKE casa qualquer caractere: D'AGUA continua achando
    private val termo = Parameter.termoLike(termo).replace(LinkPagina.PROIBIDOS, "_")

    /** [recorte] vem sempre do servidor, na primeira pagina e nas seguintes. */
    fun consultar(sql: SqlQueriesService, recorte: List<Parameter> = emptyList()): OData =
        sql.execute(view, recorte + Parameter(parametro, "'%$termo%'") + LinkPagina.posicao(pular))!!

    fun <T> comLinkProprio(lida: NextLink<T>): NextLink<T> = LinkPagina(view, parametro).montar(lida, listOf(termo), pular)

    companion object {
        /** [digitado] prepara o que a pessoa digitou; o termo do link ja passou por ele. */
        fun de(texto: String, view: String, parametro: String, digitado: (String) -> String): PaginaBusca {
            if (!texto.startsWith("SQLQueries('")) return PaginaBusca(view, parametro, digitado(texto), 0)
            val pagina = LinkPagina(view, parametro).ler(texto)
            return PaginaBusca(view, parametro, pagina.valores.single(), pagina.pular)
        }
    }
}
