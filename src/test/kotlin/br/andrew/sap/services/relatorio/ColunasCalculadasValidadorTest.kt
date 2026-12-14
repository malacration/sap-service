package br.andrew.sap.services.relatorio

import br.andrew.sap.model.relatorio.ColunaCalculada
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Regras de campo (id, nome, cor, casas) e mensagens; as regras da formula estao em FormulaVetoresTest. */
class ColunasCalculadasValidadorTest {
    private val catalogo = NecessidadeProducaoCatalogo()
    private val base = ColunaCalculada("c_abcd1234", "Saldo", "{estoque} - {pedido}")

    private fun recusa(vararg c: ColunaCalculada, trecho: String, codigo: CodigoFormula? = null) {
        val e = assertThrows<CalculadaInvalidaException> { ColunasCalculadasValidador.validar(c.toList(), catalogo) }
        assertTrue(e.message.contains(trecho), e.message)
        assertEquals(codigo, e.codigo)
    }

    @Test
    fun `id fora do padrao ou repetido`() {
        for (id in listOf("abc", "c_ABCD1234", "c_abcd123", "c_abcd12345", "x_abcd1234", "c_abcd-234")) recusa(base.copy(id = id), trecho = "id inválido")
        recusa(base, base.copy(nome = "Outro"), trecho = "id repetido")
    }

    @Test
    fun `nome de 1 a 40 sem controle, unico sem diferenciar maiusculas e diferente dos rotulos do catalogo`() {
        recusa(base.copy(nome = "   "), trecho = "de 1 a 40")
        recusa(base.copy(nome = "x".repeat(41)), trecho = "de 1 a 40")
        recusa(base.copy(nome = "Sa\tldo"), trecho = "controle")
        recusa(base, base.copy(id = "c_abcd5678", nome = " SALDO "), trecho = "outra coluna calculada")
        recusa(base.copy(nome = "estoque"), trecho = "igual ao de uma coluna")
        recusa(base.copy(nome = "Sem Previsão"), trecho = "igual ao de uma coluna")
        assertEquals("x".repeat(40), ColunasCalculadasValidador.validar(listOf(base.copy(nome = " " + "x".repeat(40) + " ")), catalogo).single().nome)
    }

    @Test
    fun `cor e casas`() {
        recusa(base.copy(cor = "#12345"), trecho = "cor inválida")
        recusa(base.copy(casas = 5), trecho = "0 a 4")
        recusa(base.copy(casas = -1), trecho = "0 a 4")
        for (casas in 0..4) ColunasCalculadasValidador.validar(listOf(base.copy(cor = "#aBcDeF", casas = casas)), catalogo)
        assertEquals(2, ColunaCalculada("c_abcd1234", "A", "1").casas)
        assertNull(ColunaCalculada("c_abcd1234", "A", "1").cor)
    }

    @Test
    fun `mensagem de ciclo traz o caminho pelos nomes e a de formula nomeia a coluna`() {
        val a = ColunaCalculada("c_aaaaaaaa", "A", "{c_bbbbbbbb}")
        val b = ColunaCalculada("c_bbbbbbbb", "B", "{c_aaaaaaaa}")
        recusa(a, b, trecho = "A -> B -> A", codigo = CodigoFormula.CICLO)
        recusa(base.copy(formula = "{estoque} +"), trecho = "Coluna calculada 'Saldo'", codigo = CodigoFormula.SINTAXE)
    }
}
