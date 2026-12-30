package br.andrew.sap.services.comercial.troca

import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.ItemTroca
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.services.comercial.StatusBoletoAdiantamento
import br.andrew.sap.services.comercial.StatusBoletoAdiantamentoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate

/** Ajustes da revisao: linha escolhida na remocao, vencimento em dia preservado e pagamento no banco. */
class TrocaRevisaoTest {
    private fun contratoDuasLinhas() = Contrato(1, "C1", mutableListOf(
        Item("A", "Produto A", 10.0, 100.0, 10.0, 0.0, 0.0, "SC").also { it.LineId = 0 },
        Item("A", "Produto A", 12.0, 50.0, 12.0, 0.0, 0.0, "SC").also { it.LineId = 1 },
    ), 45, "X", 2).also { it.DocEntry = 700 }

    @Test fun `remocao tira da linha escolhida e credita o preco dela`() {
        val contrato = contratoDuasLinhas()
        val diferenca = contrato.troca(PedidoTroca("700", listOf(ItemTroca("A", 50.0, 12.0, LineId = 1))), mock(), mock())
        assertEquals(0, diferenca.compareTo(BigDecimal("-600")), diferenca.toPlainString())
        assertEquals(listOf(0), contrato.itens.map { it.LineId })
        assertEquals(100.0, contrato.itens.single().U_quantity)
    }

    @Test fun `sem linha informada continua pela ordem do contrato`() {
        val contrato = contratoDuasLinhas()
        val diferenca = contrato.troca(PedidoTroca("700", listOf(ItemTroca("A", 50.0, 10.0))), mock(), mock())
        assertEquals(0, diferenca.compareTo(BigDecimal("-500")), diferenca.toPlainString())
    }
}
