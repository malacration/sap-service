package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EstadoVinculoAdiantamentoTest {
    @Test
    fun `reconhece estado original e changeset aplicado`() {
        val antigo = EstadoAdiantamentoAnterior(10, 1, false)
        val devolvido = EstadoAdiantamentoAnterior(10, null, true)
        assertEquals(EstadoVinculoAdiantamento.NAO_INICIADO, estadoVinculoAdiantamento(1, null, setOf(10), listOf(antigo)))
        assertEquals(EstadoVinculoAdiantamento.CONCLUIDO, estadoVinculoAdiantamento(1, 1, setOf(10), listOf(devolvido)))
        assertEquals(EstadoVinculoAdiantamento.NAO_INICIADO, estadoVinculoAdiantamento(1, null, emptySet(), emptyList()))
        assertEquals(EstadoVinculoAdiantamento.CONCLUIDO, estadoVinculoAdiantamento(1, 1, emptySet(), emptyList()))
    }

    @Test
    fun `estado misto ou vinculado a outro contrato nunca deve ser completado automaticamente`() {
        val antigo = EstadoAdiantamentoAnterior(10, 1, false)
        val devolvido = EstadoAdiantamentoAnterior(11, null, true)
        val incompleto = EstadoAdiantamentoAnterior(10, null, false)
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 1, setOf(10), listOf(antigo)))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, null, setOf(11), listOf(devolvido)))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 1, setOf(10), listOf(incompleto)))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 2, emptySet(), emptyList()))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 1, setOf(10, 11), listOf(antigo, devolvido)))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 1, setOf(10), emptyList()))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 1, setOf(10, 11), listOf(antigo, antigo)))
    }
}
