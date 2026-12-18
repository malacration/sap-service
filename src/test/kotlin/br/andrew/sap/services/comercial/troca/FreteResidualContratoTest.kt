package br.andrew.sap.services.comercial.troca

import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.AdditionalExpenses
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.Product
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class FreteResidualContratoTest {

    private fun nota(item: String, qtd: Double, frete: Double, tipo: DocumentTypes = DocumentTypes.oInvoices,
                     baseAdiantamento: Boolean = false) =
        Document("C0001", null, listOf(Product(item, qtd.toString(), "1", 0).also {
            if (baseAdiantamento) it.BaseType = DocumentTypes.oDownPayments.value
        }), "2").also {
            it.docObjectCode = tipo
            it.U_entrega_vf = 1
            it.documentAdditionalExpenses = mutableListOf(AdditionalExpenses.frete(frete))
        }

    @Test
    fun `saldo desconta notas de entrega e soma devolucoes, ignorando devolucao de adiantamento`() {
        val entregas = listOf(
            nota("A", 370.0, 2664.0),
            nota("A", 30.0, 216.0),
            nota("A", 210.0, 1512.0, DocumentTypes.oCreditNotes),
            nota("ADT", 23082.24, 0.0, DocumentTypes.oCreditNotes, baseAdiantamento = true),
        )
        val s = FreteResidualContrato.saldo(2880.0, 400.0, entregas)
        assertEquals(BigDecimal("1368.00"), s.freteFaturado)
        assertEquals(0, BigDecimal("190").compareTo(s.quantidadeFaturada))
        assertEquals(BigDecimal("7.2000"), s.porUnidade())
        assertEquals(BigDecimal("115.20"), s.freteDe(BigDecimal("16")))
    }

    @Test
    fun `entregue por item e liquido de devolucoes`() {
        val entregue = FreteResidualContrato.entreguePorItem(listOf(
            nota("A", 20.0, 0.0), nota("B", 5.0, 0.0), nota("A", 3.0, 0.0, DocumentTypes.oCreditNotes)))
        assertEquals(0, BigDecimal("17").compareTo(entregue["A"]))
        assertEquals(0, BigDecimal("5").compareTo(entregue["B"]))
    }
}
