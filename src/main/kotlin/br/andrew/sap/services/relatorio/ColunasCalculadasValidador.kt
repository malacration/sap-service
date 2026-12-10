package br.andrew.sap.services.relatorio

import br.andrew.sap.model.relatorio.CatalogoRelatorio
import br.andrew.sap.model.relatorio.ColunaCalculada
import br.andrew.sap.model.relatorio.TipoCampo
import java.util.Locale

/** Valida as colunas calculadas de uma visao (o front calcula; aqui so se garante que a formula e segura de salvar). */
object ColunasCalculadasValidador {
    const val MAX_CALCULADAS = 20
    const val MAX_CADEIA = 10
    const val MAX_NOME = 40
    private val ID = Regex("^c_[0-9a-z]{8}$")
    private val COR = Regex("^#[0-9a-fA-F]{6}$")

    /** Devolve as calculadas normalizadas (nome sem espacos nas pontas). */
    fun validar(calculadas: List<ColunaCalculada>, catalogo: CatalogoRelatorio): List<ColunaCalculada> {
        if (calculadas.size > MAX_CALCULADAS) falha(CodigoFormula.LIMITE, "No máximo $MAX_CALCULADAS colunas calculadas por visão.")

        val normalizadas = calculadas.map { it.copy(nome = Formula.aparar(it.nome)) }
        val ids = mutableSetOf<String>()
        val nomes = mutableSetOf<String>()
        val rotulos = (catalogo.campos.map { it.rotulo } + "Produto").map { it.lowercase(Locale.ROOT) }.toSet()
        // Ate o id e o nome passarem nos limites a coluna e identificada pela posicao: nao se ecoa texto do cliente sem tamanho garantido.
        for ((i, c) in normalizadas.withIndex()) {
            val quem = "Coluna calculada nº ${i + 1}"
            if (!ID.matches(c.id)) falha(null, "$quem: id inválido (use c_ e 8 caracteres de 0-9 a-z).")
            if (!ids.add(c.id)) falha(null, "$quem: id repetido '${c.id}'.")
            if (c.nome.isEmpty() || c.nome.length > MAX_NOME) falha(null, "$quem: o nome deve ter de 1 a $MAX_NOME caracteres.")
            if (c.nome.codePoints().anyMatch { Formula.ehInvisivel(it) }) falha(null, "$quem: o nome não pode ter caracteres de controle ou invisíveis.")
            val chave = c.nome.lowercase(Locale.ROOT)
            if (!nomes.add(chave)) falha(null, "$quem: já existe outra coluna calculada com esse nome.")
            if (chave in rotulos) falha(null, "$quem: o nome é igual ao de uma coluna do relatório (ou 'Produto').")
            if (c.cor != null && !COR.matches(c.cor)) falha(null, "$quem: cor inválida, use #RRGGBB.")
            if (c.casas !in 0..4) falha(null, "$quem: casas decimais deve ser de 0 a 4.")
        }

        val numericos = catalogo.campos.filter { it.tipo == TipoCampo.QUANTIDADE }.map { it.id }.toSet()
        val textos = catalogo.campos.filter { it.tipo != TipoCampo.QUANTIDADE }.map { it.id }.toSet()
        val dependencias = mutableMapOf<String, List<String>>()
        for (c in normalizadas) {
            val quem = quem(c)
            val no = try {
                Formula.analisar(c.formula)
            } catch (e: CalculadaInvalidaException) {
                falha(e.codigo, "$quem: ${e.message}.")
            }
            val refs = Formula.referencias(no)
            for (ref in refs) {
                if (ref in textos) falha(CodigoFormula.REF_DESCONHECIDA, "$quem: {$ref} não é uma coluna numérica.")
                if (ref !in numericos && ref !in ids) falha(CodigoFormula.REF_DESCONHECIDA, "$quem: a coluna {$ref} não existe.")
            }
            if (Formula.divideConstanteZero(no)) falha(CodigoFormula.DIV_ZERO_CONSTANTE, "$quem: divisão por zero (o divisor vale sempre 0).")
            dependencias[c.id] = refs.filter { it in ids }
        }

        val porId = normalizadas.associateBy { it.id }
        achaCiclo(normalizadas, dependencias)?.let { caminho ->
            falha(CodigoFormula.CICLO, "${quem(porId.getValue(caminho.first()))}: referência circular ${caminho.joinToString(" -> ") { porId.getValue(it).nome }}.")
        }
        val profundidade = mutableMapOf<String, Int>()
        fun cadeia(id: String): Int = profundidade.getOrPut(id) { 1 + (dependencias.getValue(id).maxOfOrNull { cadeia(it) } ?: 0) }
        for (c in normalizadas) {
            if (cadeia(c.id) > MAX_CADEIA) falha(CodigoFormula.LIMITE, "${quem(c)}: depende de colunas calculadas encadeadas demais (máximo $MAX_CADEIA).")
        }
        return normalizadas
    }

    /** Primeiro ciclo achado (ids, repetindo o primeiro no fim), na ordem das colunas; nulo se nao ha. */
    private fun achaCiclo(colunas: List<ColunaCalculada>, deps: Map<String, List<String>>): List<String>? {
        val concluidas = mutableSetOf<String>()
        val pilha = mutableListOf<String>()
        fun visita(id: String): List<String>? {
            val i = pilha.indexOf(id)
            if (i >= 0) return pilha.subList(i, pilha.size) + id
            if (id in concluidas) return null
            pilha += id
            for (d in deps.getValue(id)) visita(d)?.let { return it }
            pilha.removeLast()
            concluidas += id
            return null
        }
        for (c in colunas) visita(c.id)?.let { return it }
        return null
    }

    private fun quem(c: ColunaCalculada) = "Coluna calculada '${c.nome.ifEmpty { c.id }}'"

    private fun falha(codigo: CodigoFormula?, mensagem: String): Nothing = throw CalculadaInvalidaException(codigo, mensagem)
}
