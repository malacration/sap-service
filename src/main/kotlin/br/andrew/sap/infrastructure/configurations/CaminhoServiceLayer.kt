package br.andrew.sap.infrastructure.configurations

/** Caminho do Service Layer para o log, sem as chaves dos registros: elas trazem codigo de cliente, documento e afins. */
object CaminhoServiceLayer {
    // quantificadores possessivos: o texto do log pode ser longo e ter aspas sem par, e nao pode travar nem estourar a pilha
    private val CHAVE = Regex("\\((?:'[^']*+'|[^'()]++)*+\\)")
    /** Um caminho no meio de um texto: vai ate o espaco, as aspas ou a consulta, menos dentro da chave. O final cobre a chave sem fim. */
    private val NO_TEXTO = Regex("/b1s/(?:\\((?:'[^'\\n]*+'|[^'()\\n]++)*+\\)|[^\\s\"'()?<>]++)*+(?:\\('[^\"\\n]*+|\\([^\\s\"]*+)?")
    /** O nome da consulta diz qual view demorou e fica; nome com um numero comprido pode ser um valor, e nao fica. */
    private val CONSULTA = Regex("SQLQueries\\('(?!.*\\d{3})[A-Za-z0-9_.-]+'\\)")

    /** Mensagem ou pilha de erro: mascara cada endereco do Service Layer e deixa o resto como veio. */
    fun mascararTexto(texto: String): String =
        if ("/b1s/" !in texto) texto else NO_TEXTO.replace(texto) {
            // nenhum endereco de verdade e tao longo: nem procura as chaves uma a uma
            if (it.value.length > 4_000) it.value.substringBefore('(').take(4_000) + "(…)" else mascarar(it.value)
        }

    fun mascarar(caminho: String?): String {
        if (caminho == null) return ""
        val consulta = CONSULTA.find(caminho)?.takeIf { caminho.startsWith("SQLQueries", it.range.first) && '(' !in caminho.substring(0, it.range.first) }
        val inicio = consulta?.range?.last?.plus(1) ?: 0
        val resto = CHAVE.replace(caminho.substring(inicio), "(…)")
        // aspas ou parentese sem par: na duvida, nada do que vem depois aparece
        val solto = Regex("\\((?!…\\))").find(resto)?.range?.first
        return caminho.substring(0, inicio) + if (solto == null) resto else resto.substring(0, solto) + "(…)"
    }
}
