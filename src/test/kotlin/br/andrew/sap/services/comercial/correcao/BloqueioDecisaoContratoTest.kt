package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.services.comercial.SituacaoRecusadaException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class BloqueioDecisaoContratoTest {
    private val decisoes = mock<DecisaoContratoService>()
    private val producao = CatalogoCorrecoes("SBOGRUPOROVEMA")
    private val bloqueio = BloqueioDecisaoContrato(producao, decisoes)

    @Test fun `todo contrato a espera de decisao fica bloqueado ate um admin registra-la`() {
        assertEquals(49, producao.excluidos.size)
        producao.excluidos.map { it.contrato }.forEach { contrato ->
            whenever(decisoes.decididos(listOf(contrato))).thenReturn(emptySet())
            assertEquals("Contrato aguardando decisão sobre a devolução; procure o financeiro",
                assertThrows<SituacaoRecusadaException>("$contrato") { bloqueio.exigirLiberado(contrato) }.message)
            whenever(decisoes.decididos(listOf(contrato))).thenReturn(setOf(contrato))
            bloqueio.exigirLiberado(contrato)
        }
    }

    @Test fun `a decisao de um contrato nao libera outro`() {
        whenever(decisoes.decididos(any())).thenReturn(setOf(717))
        assertEquals(BloqueioDecisaoContrato.MENSAGEM, bloqueio.motivo(658))
        assertNull(bloqueio.motivo(717))
    }

    @Test fun `contrato so com correcoes a aplicar ou fora da lista segue e nem consulta o SAP`() {
        val soCorrecoes = producao.itens.map { it.contrato }.toSet() - producao.excluidos.map { it.contrato }.toSet()
        assertEquals(64, soCorrecoes.size)
        (soCorrecoes + 1).forEach { assertNull(bloqueio.motivo(it), "$it") }
        assertNull(BloqueioDecisaoContrato(CatalogoCorrecoes("HOMOLOG"), decisoes).motivo(717))
        verifyNoInteractions(decisoes)
    }

    @Test fun `sem ler o historico nao libera e o erro nao e recusa de negocio`() {
        whenever(decisoes.decididos(any())).thenThrow(IllegalStateException("sap-odbc fora"))
        assertEquals("sap-odbc fora", assertThrows<IllegalStateException> { bloqueio.exigirLiberado(717) }.message)
    }
}
