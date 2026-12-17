package br.andrew.sap.model

import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.adiantamento.ApropriacaoAdiantamento
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class ApropriacaoAdiantamentoTests {


    @Test
    fun teste(){
        val adiantamento1 = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal.ZERO
            it.DocTotal = "100.00"
        }
        val adiantamentos : List<DownPayment> = listOf(
            adiantamento1
        )
        val invoice = Invoice("","", listOf(),"").also {
            it.DocTotal = "100"
        }
        val resultado = ApropriacaoAdiantamento(invoice,adiantamentos).get()

        Assertions.assertEquals(1,resultado.size)
        Assertions.assertEquals(1,resultado.get(0).docEntry)
    }

    @Test
    fun naoTemPropriacao(){
        val adiantamento1 = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal(100)
            it.DocTotal = "100.00"
        }
        val adiantamentos : List<DownPayment> = listOf(
            adiantamento1
        )
        val invoice = Invoice("","", listOf(),"").also {
            it.DocTotal = "120"
        }
        val resultado = ApropriacaoAdiantamento(invoice,adiantamentos).get()

        Assertions.assertEquals(0,resultado.size)
    }


    @Test
    fun `3 adiantamento, volta 2`(){
        val adiantamento1 = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal.ZERO
            it.DocTotal = "100.00"
        }
        val adiantamento2 = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal.ZERO
            it.DocTotal = "100.00"
        }
        val adiantamento3 = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal.ZERO
            it.DocTotal = "100.00"
        }

        val invoice = Invoice("","", listOf(),"")
        invoice.DocTotal = "150"
        val adiantamentos : List<DownPayment> = listOf(
            adiantamento1,adiantamento2,adiantamento3
        )
        val resultado = ApropriacaoAdiantamento(invoice,adiantamentos).get()

        Assertions.assertEquals(2,resultado.size)
    }

    @Test
    fun `calcular retorna diferenca dentro do spread`(){
        val adiantamento1 = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal.ZERO
            it.DocTotal = "100.00"
        }
        val invoice = Invoice("","", listOf(),"").also {
            it.DocTotal = "100.05"
        }
        val resultado = ApropriacaoAdiantamento(invoice, listOf(adiantamento1)).calcular()

        Assertions.assertEquals(1, resultado.downPayments.size)
        Assertions.assertEquals(0, BigDecimal("0.05").compareTo(resultado.diferenca))
    }

    @Test
    fun `calcular retorna diferenca fora do spread mesmo com adiantamento parcial`(){
        val adiantamento1 = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal.ZERO
            it.DocTotal = "100.00"
        }
        val invoice = Invoice("","", listOf(),"").also {
            it.DocTotal = "100.50"
        }
        val resultado = ApropriacaoAdiantamento(invoice, listOf(adiantamento1)).calcular()

        Assertions.assertEquals(1, resultado.downPayments.size)
        Assertions.assertEquals(0, BigDecimal("0.50").compareTo(resultado.diferenca))
        Assertions.assertTrue(resultado.diferenca.compareTo(BigDecimal("0.10")) > 0)
    }

    @Test
    fun `calcular sem nenhum adiantamento disponivel retorna lista vazia e diferenca total`(){
        val adiantamento1 = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal(100)
            it.DocTotal = "100.00"
        }
        val invoice = Invoice("","", listOf(),"").also {
            it.DocTotal = "120"
        }
        val resultado = ApropriacaoAdiantamento(invoice, listOf(adiantamento1)).calcular()

        Assertions.assertEquals(0, resultado.downPayments.size)
        Assertions.assertEquals(0, BigDecimal("120").compareTo(resultado.diferenca))
    }

    @Test
    fun apropriaPeloTotalInformado(){
        val adiantamento = DownPayment("","", listOf(),"").also {
            it.docEntry = 1
            it.docNum = "1"
            it.apropriado = BigDecimal.ZERO
            it.DocTotal = "24044.00"
        }
        val invoice = Invoice("","", listOf(),"").also { it.DocTotal = "22240.70" }
        val resultado = ApropriacaoAdiantamento(invoice, listOf(adiantamento), BigDecimal("9617.60")).get()

        Assertions.assertEquals(1,resultado.size)
        Assertions.assertEquals(0, BigDecimal("9617.60").compareTo(resultado[0].grossAmountToDraw))
    }
}
