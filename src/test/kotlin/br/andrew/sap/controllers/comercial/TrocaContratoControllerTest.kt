package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.troca.PreviaDivergenteException
import br.andrew.sap.services.comercial.troca.PreviaTroca
import br.andrew.sap.services.comercial.troca.SaldoFreteTroca
import br.andrew.sap.services.comercial.troca.TrocaContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.http.HttpStatus
import java.math.BigDecimal

/** A tela distingue a previa divergente (refaz a previa) do contrato ocupado e da liberacao faltante. */
class TrocaContratoControllerTest {

    @Test
    fun `previa divergente responde 409 com o codigo e a previa recalculada`() {
        val z = BigDecimal.ZERO
        val previa = PreviaTroca(658, "ENTREGA", z, z, z, z, z, z, z, z, z, z, SaldoFreteTroca(z, z, null), null, null,
            BigDecimal("10.00"), listOf(), listOf(), listOf(), listOf(), listOf(), listOf())

        val resposta = TrocaContratoController(mock<TrocaContratoService>())
            .divergente(PreviaDivergenteException("frete de R$ 1.00 para R$ 2.00", previa))

        assertEquals(HttpStatus.CONFLICT, resposta.statusCode)
        val corpo = resposta.body!!
        assertEquals("PREVIA_DIVERGENTE", corpo["codigo"])
        assertSame(previa, corpo["previa"])
        assertEquals("Os valores da troca mudaram desde a previa (frete de R$ 1.00 para R$ 2.00). Revise a previa e confirme de novo.",
            corpo["mensagem"])
    }
}
