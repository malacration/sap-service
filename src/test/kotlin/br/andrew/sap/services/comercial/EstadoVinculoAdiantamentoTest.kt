package br.andrew.sap.services.comercial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EstadoVinculoAdiantamentoTest {
    @Test
    fun `reconhece estado original e changeset aplicado`() {
        val antigo = EstadoAdiantamentoAnterior(1, false)
        val devolvido = EstadoAdiantamentoAnterior(null, true)
        assertEquals(EstadoVinculoAdiantamento.NAO_INICIADO, estadoVinculoAdiantamento(1, null, listOf(antigo)))
        assertEquals(EstadoVinculoAdiantamento.CONCLUIDO, estadoVinculoAdiantamento(1, 1, listOf(devolvido)))
        assertEquals(EstadoVinculoAdiantamento.NAO_INICIADO, estadoVinculoAdiantamento(1, null, emptyList()))
        assertEquals(EstadoVinculoAdiantamento.CONCLUIDO, estadoVinculoAdiantamento(1, 1, emptyList()))
    }

    @Test
    fun `estado misto ou vinculado a outro contrato nunca deve ser completado automaticamente`() {
        val antigo = EstadoAdiantamentoAnterior(1, false)
        val devolvido = EstadoAdiantamentoAnterior(null, true)
        val incompleto = EstadoAdiantamentoAnterior(null, false)
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 1, listOf(antigo)))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, null, listOf(devolvido)))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 1, listOf(incompleto)))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 2, emptyList()))
        assertEquals(EstadoVinculoAdiantamento.MISTO, estadoVinculoAdiantamento(1, 1, listOf(antigo, devolvido)))
    }
}
