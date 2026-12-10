package br.andrew.sap.services.relatorio

import br.andrew.sap.model.relatorio.ColunaCalculada
import br.andrew.sap.infrastructure.json.JacksonMappers
import tools.jackson.databind.JsonNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows

/**
 * Roda os vetores compartilhados com o front (src/test/resources/formulas/vetores.json): todos os de validacao
 * contra o validador real e todos os de avaliacao contra um avaliador de teste, que so existe para provar que
 * os vetores entregues ao front sao coerentes com a especificacao.
 */
class FormulaVetoresTest {
    private val raiz: JsonNode = JacksonMappers.plain().readTree(javaClass.getResourceAsStream("/formulas/vetores.json"))
    private val catalogo = NecessidadeProducaoCatalogo()

    private fun calculadas(caso: JsonNode) = caso["calculadas"].values().map {
        ColunaCalculada(it["id"].asText(), it["nome"].asText(), it["formula"].asText())
    }

    @TestFactory
    fun validacao(): List<DynamicTest> = raiz["validacao"].values().map { caso ->
        dynamicTest(caso["descricao"].asText()) {
            if (caso["valido"].asBoolean()) {
                assertEquals(caso["calculadas"].size(), ColunasCalculadasValidador.validar(calculadas(caso), catalogo).size)
            } else {
                val e = assertThrows<CalculadaInvalidaException> { ColunasCalculadasValidador.validar(calculadas(caso), catalogo) }
                assertEquals(caso["erro"].asText(), e.codigo?.name, e.message)
            }
        }
    }

    private class ErroLinha(val codigo: String) : RuntimeException(codigo)

    @TestFactory
    fun nomes(): List<DynamicTest> = raiz["nomes"].values().map { caso ->
        dynamicTest(caso["descricao"].asText() + " [" + caso["nome"].asText().trim() + "]") {
            val c = listOf(ColunaCalculada("c_abcd1234", caso["nome"].asText(), "1"))
            if (caso["valido"].asBoolean()) ColunasCalculadasValidador.validar(c, catalogo)
            else assertThrows<CalculadaInvalidaException> { ColunasCalculadasValidador.validar(c, catalogo) }
        }
    }

    private fun avalia(no: No, valor: (String) -> Double): Double {
        val r = when (no) {
            is Numero -> no.valor
            is Ref -> valor(no.id)
            is Negativo -> -avalia(no.operando, valor)
            is Binario -> {
                val a = avalia(no.esq, valor)
                val b = avalia(no.dir, valor)
                when (no.op) {
                    '+' -> a + b
                    '-' -> a - b
                    '*' -> a * b
                    else -> if (b == 0.0) throw ErroLinha("DIV_ZERO") else a / b
                }
            }
        }
        if (r.isNaN() || r.isInfinite()) throw ErroLinha("NAO_FINITO")
        return r
    }

    @TestFactory
    fun avaliacao(): List<DynamicTest> = raiz["avaliacao"].values().map { caso ->
        dynamicTest(caso["descricao"].asText()) {
            val colunas = calculadas(caso).associateBy { it.id }
            ColunasCalculadasValidador.validar(colunas.values.toList(), catalogo)
            val valores = caso["valores"]
            fun valorDe(id: String): Double {
                colunas[id]?.let {
                    return try { avalia(Formula.analisar(it.formula), ::valorDe) } catch (e: ErroLinha) { throw ErroLinha("DEPENDENCIA") }
                }
                val v = valores[id]
                return when {
                    v == null || v.isNull || (v.isTextual && v.asText().isEmpty()) -> throw ErroLinha("SEM_VALOR")
                    v.isTextual -> v.asText().toDoubleOrNull() ?: throw ErroLinha("NAO_NUMERICO")
                    else -> v.asDouble()
                }
            }
            val alvo = caso["alvo"].asText()
            fun resolve(): Double = avalia(Formula.analisar(colunas.getValue(alvo).formula), ::valorDe)
            if (caso.has("erro")) {
                assertEquals(caso["erro"].asText(), assertThrows<ErroLinha> { resolve() }.codigo)
            } else {
                val esperado = caso["resultado"].asDouble()
                val obtido = resolve()
                assertTrue(Math.abs(esperado - obtido) <= 1e-9, "esperado $esperado, obtido $obtido")
            }
        }
    }
}
