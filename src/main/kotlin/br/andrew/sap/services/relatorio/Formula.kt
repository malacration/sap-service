package br.andrew.sap.services.relatorio

enum class CodigoFormula { SINTAXE, PARENTESES, REF_DESCONHECIDA, CICLO, DIV_ZERO_CONSTANTE, LIMITE }

/** `codigo` nulo = erro de campo da coluna (id, nome, cor, casas), nao da formula. */
class CalculadaInvalidaException(val codigo: CodigoFormula?, override val message: String) : RuntimeException(message)

sealed interface No
data class Numero(val valor: Double) : No
data class Ref(val id: String) : No
data class Negativo(val operando: No) : No
data class Binario(val op: Char, val esq: No, val dir: No) : No

/**
 * Gramatica (sem dependencias): expr := term (('+'|'-') term)* ; term := unary (('*'|'/') unary)* ;
 * unary := '-' unary | primary ; primary := NUMERO | '{' id '}' | '(' expr ')'.
 * Ordem das checagens (o front repete): tamanho > 500 -> LIMITE; varredura de caracteres (SINTAXE);
 * mais de 100 tokens -> LIMITE; parse da esquerda para a direita (SINTAXE/PARENTESES; profundidade > 20 -> LIMITE).
 */
object Formula {
    const val MAX_CARACTERES = 500
    const val MAX_TOKENS = 100
    const val MAX_PROFUNDIDADE = 20

    private val ID_REF = Regex("^[A-Za-z0-9_]+$")

    /**
     * Espaco da formula e do trim do nome: conjunto fixo (nao depende do JDK): U+0009..U+000D, U+0020, U+00A0, U+1680,
     * U+2000..U+200A, U+2028, U+2029, U+202F, U+205F, U+3000. Fora dele (U+FEFF, U+200B, U+0085, U+001C..U+001F, U+180E...) e caractere invalido.
     */
    fun ehEspaco(c: Char): Boolean = c in '\u0009'..'\u000D' || c == ' ' || c == '\u00A0' || c == '\u1680' || c in '\u2000'..'\u200A' ||
        c == '\u2028' || c == '\u2029' || c == '\u202F' || c == '\u205F' || c == '\u3000'

    /** Controle (Cc), formato/invisivel (Cf) ou separador de linha/paragrafo (Zl/Zp): nao entra em nome de coluna. */
    fun ehInvisivel(codePoint: Int): Boolean = when (Character.getType(codePoint).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true
        else -> false
    }

    fun aparar(texto: String): String = texto.trim { ehEspaco(it) }

    private class Tok(val tipo: Char, val texto: String)

    fun analisar(texto: String): No {
        if (texto.all { ehEspaco(it) }) erro(CodigoFormula.SINTAXE, "a fórmula está vazia")
        if (texto.length > MAX_CARACTERES) erro(CodigoFormula.LIMITE, "a fórmula passa de $MAX_CARACTERES caracteres")
        val tokens = varrer(texto)
        if (tokens.size > MAX_TOKENS) erro(CodigoFormula.LIMITE, "a fórmula passa de $MAX_TOKENS elementos (números, colunas, operadores e parênteses)")
        return Parser(tokens).analisar()
    }

    private fun erro(codigo: CodigoFormula, mensagem: String): Nothing = throw CalculadaInvalidaException(codigo, mensagem)

    private fun varrer(texto: String): List<Tok> {
        val tokens = mutableListOf<Tok>()
        var i = 0
        while (i < texto.length) {
            val c = texto[i]
            when {
                ehEspaco(c) -> i++
                c in '0'..'9' -> {
                    val inicio = i
                    while (i < texto.length && texto[i] in '0'..'9') i++
                    if (i < texto.length && texto[i] == '.') {
                        i++
                        if (i >= texto.length || texto[i] !in '0'..'9') erro(CodigoFormula.SINTAXE, "número inválido: use dígitos depois do ponto decimal")
                        while (i < texto.length && texto[i] in '0'..'9') i++
                    }
                    tokens += Tok('N', texto.substring(inicio, i))
                }
                c == '{' -> {
                    val fim = texto.indexOf('}', i)
                    if (fim < 0) erro(CodigoFormula.SINTAXE, "falta fechar a chave '}' da referência")
                    val id = texto.substring(i + 1, fim)
                    if (!ID_REF.matches(id)) erro(CodigoFormula.SINTAXE, "referência inválida: {$id}")
                    tokens += Tok('R', id)
                    i = fim + 1
                }
                c == '+' || c == '-' || c == '*' || c == '/' -> { tokens += Tok('O', c.toString()); i++ }
                c == '(' || c == ')' -> { tokens += Tok(c, c.toString()); i++ }
                else -> erro(
                    CodigoFormula.SINTAXE,
                    if (ehInvisivel(c.code)) "caractere invisível não permitido (U+%04X)".format(c.code) else "caractere inválido '$c'",
                )
            }
        }
        if (tokens.isEmpty()) erro(CodigoFormula.SINTAXE, "a fórmula está vazia")
        return tokens
    }

    private class Parser(val tokens: List<Tok>) {
        var pos = 0
        var profundidade = 0

        fun analisar(): No {
            val no = expr()
            if (pos < tokens.size) {
                if (tokens[pos].tipo == ')') erro(CodigoFormula.PARENTESES, "há um ')' sem o '(' correspondente")
                erro(CodigoFormula.SINTAXE, "falta um operador antes de '${tokens[pos].texto}'")
            }
            return no
        }

        private fun operador(vararg ops: Char): Char? {
            val t = tokens.getOrNull(pos) ?: return null
            if (t.tipo == 'O' && t.texto[0] in ops) { pos++; return t.texto[0] }
            return null
        }

        private fun expr(): No {
            var esq = termo()
            while (true) esq = Binario(operador('+', '-') ?: return esq, esq, termo())
        }

        private fun termo(): No {
            var esq = unario()
            while (true) esq = Binario(operador('*', '/') ?: return esq, esq, unario())
        }

        private fun entrar() {
            if (++profundidade > MAX_PROFUNDIDADE) erro(CodigoFormula.LIMITE, "parênteses e sinais de menos aninhados além de $MAX_PROFUNDIDADE níveis")
        }

        private fun unario(): No {
            if (operador('-') != null) {
                entrar()
                val no = Negativo(unario())
                profundidade--
                return no
            }
            return primario()
        }

        private fun primario(): No {
            val t = tokens.getOrNull(pos) ?: erro(CodigoFormula.SINTAXE, "a fórmula termina esperando um número ou coluna")
            when (t.tipo) {
                'N' -> { pos++; return Numero(t.texto.toDouble()) }
                'R' -> { pos++; return Ref(t.texto) }
                '(' -> {
                    pos++
                    entrar()
                    val no = expr()
                    if (tokens.getOrNull(pos)?.tipo != ')') {
                        if (pos >= tokens.size) erro(CodigoFormula.PARENTESES, "falta fechar um parêntese")
                        erro(CodigoFormula.SINTAXE, "falta um operador antes de '${tokens[pos].texto}'")
                    }
                    pos++
                    profundidade--
                    return no
                }
                else -> erro(CodigoFormula.SINTAXE, "falta um número ou coluna antes de '${t.texto}'")
            }
        }
    }

    /** Ids referenciados, na ordem em que aparecem, sem repetir. */
    fun referencias(no: No): List<String> = LinkedHashSet<String>().also { coletar(no, it) }.toList()

    private fun coletar(no: No, out: MutableSet<String>) {
        when (no) {
            is Ref -> out += no.id
            is Numero -> {}
            is Negativo -> coletar(no.operando, out)
            is Binario -> { coletar(no.esq, out); coletar(no.dir, out) }
        }
    }

    /** Valor da subarvore se nao tiver referencia (IEEE double, como o front); nulo se depender de coluna. */
    fun constante(no: No): Double? = when (no) {
        is Numero -> no.valor
        is Ref -> null
        is Negativo -> constante(no.operando)?.let { -it }
        is Binario -> {
            val a = constante(no.esq)
            val b = constante(no.dir)
            if (a == null || b == null) null else when (no.op) {
                '+' -> a + b
                '-' -> a - b
                '*' -> a * b
                else -> a / b
            }
        }
    }

    /** Algum divisor sem referencias vale 0 (0, 1-1, 0*3...). Divisor com coluna nao entra: so o runtime sabe. */
    fun divideConstanteZero(no: No): Boolean = when (no) {
        is Numero, is Ref -> false
        is Negativo -> divideConstanteZero(no.operando)
        is Binario -> divideConstanteZero(no.esq) || divideConstanteZero(no.dir) ||
            (no.op == '/' && constante(no.dir).let { it != null && it == 0.0 })
    }
}
