package br.andrew.sap.services.abstracts

import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.services.comercial.PedidoRecusadoException
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Link de "mais resultados" de uma consulta ([view]). Ele vai para a tela e volta de la, entao so leva [parametros] que a propria
 * tela escolheu e a posicao; o recorte de quem pede (vendedor, filiais) fica fora e e posto de novo pelo servidor. O link do SAP
 * nunca sai daqui nem volta para ele: com o endereco recebido, o login do portal leria qualquer coisa do SAP.
 */
class LinkPagina(view: String, private vararg val parametros: String) {
    private val inicio = "SQLQueries('$view')/List?"
    private val formato = Regex(Regex.escape(inicio) + parametros.joinToString("") { Regex.escape(it) + "=([^&]*)&" } + "\\\$skip=(\\d+)")

    /** [valores] na ordem de [parametros]. */
    class Pagina(val valores: List<String>, val pular: Int)

    /** Recusa tudo que nao for exatamente um link montado por [montar]. */
    fun ler(link: String): Pagina {
        fun recusar(): Nothing = throw PedidoRecusadoException("Página inválida; faça a busca de novo")
        val grupos = formato.matchEntire(link)?.groupValues?.drop(1) ?: recusar()
        val pular = grupos.last().toIntOrNull()?.takeIf { it > 0 } ?: recusar()
        return try { Pagina(grupos.dropLast(1).map { URLDecoder.decode(it, Charsets.UTF_8) }, pular) } catch (e: IllegalArgumentException) { recusar() }
    }

    /** Troca o link do SAP em [lida], que comecou em [pular], pelo daqui. */
    fun <T> montar(lida: NextLink<T>, valores: List<Any>, pular: Int): NextLink<T> {
        require(valores.size == parametros.size)
        if (!lida.hasNext() || lida.content.isEmpty()) return NextLink(lida.content, "")
        val filtros = parametros.zip(valores).joinToString("") { (nome, valor) -> "$nome=${URLEncoder.encode(valor.toString(), Charsets.UTF_8)}&" }
        return NextLink(lida.content, "$inicio$filtros\$skip=${pular + lida.content.size}")
    }

    companion object {
        /** Tem significado na URL ou fecha o texto do parametro, que vai cru na URL: um & no valor traria outro parametro. */
        val PROIBIDOS = Regex("[&?#+'\"{}]")

        fun posicao(pular: Int) = if (pular > 0) listOf(Parameter("\$skip", pular)) else emptyList()

        /** Para filtro de igualdade, em que nao da para trocar o caractere por curinga. */
        fun exigirSeguro(valor: String): String =
            if (PROIBIDOS.containsMatchIn(valor)) throw PedidoRecusadoException("Filtro inválido; confira e consulte de novo") else valor
    }
}
