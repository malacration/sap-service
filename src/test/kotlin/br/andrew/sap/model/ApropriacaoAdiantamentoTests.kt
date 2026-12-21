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

    private fun adt(docEntry: Int, total: String, apropriado: String = "0") = DownPayment("", "", listOf(), "").also {
        it.docEntry = docEntry
        it.docNum = docEntry.toString()
        it.apropriado = BigDecimal(apropriado)
        it.DocTotal = total
    }

    private fun nota(total: String) = Invoice("", "", listOf(), "").also { it.DocTotal = total }

    @Test
    fun `sem tolerancia saca so o total da nota e deixa a sobra`() {
        val r = ApropriacaoAdiantamento(nota("100.00"), listOf(adt(1, "100.07"))).calcular()
        Assertions.assertEquals(0, BigDecimal("100.00").compareTo(r.downPayments.single().grossAmountToDraw))
        Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(r.sobra))
    }

    @Test
    fun `sobra dentro da tolerancia saca o adiantamento inteiro`() {
        val r = ApropriacaoAdiantamento(nota("100.00"), listOf(adt(1, "100.07")), BigDecimal("0.10")).calcular()
        Assertions.assertEquals(0, BigDecimal("100.07").compareTo(r.downPayments.single().grossAmountToDraw))
        Assertions.assertEquals(0, BigDecimal("0.07").compareTo(r.sobra))
        Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(r.diferenca))
    }

    @Test
    fun `sobra no limite da tolerancia tambem e absorvida`() {
        val r = ApropriacaoAdiantamento(nota("100.00"), listOf(adt(1, "100.10")), BigDecimal("0.10")).calcular()
        Assertions.assertEquals(0, BigDecimal("0.10").compareTo(r.sobra))
    }

    @Test
    fun `sobra acima da tolerancia fica como antes`() {
        val r = ApropriacaoAdiantamento(nota("100.00"), listOf(adt(1, "100.11")), BigDecimal("0.10")).calcular()
        Assertions.assertEquals(0, BigDecimal("100.00").compareTo(r.downPayments.single().grossAmountToDraw))
        Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(r.sobra))
    }

    @Test
    fun `sobra espalhada em dois adiantamentos inclui o que nao foi usado`() {
        // nota 150: usa 100 do primeiro e 50 do segundo; sobram 0,03 no segundo e 0,02 num terceiro
        val r = ApropriacaoAdiantamento(nota("150.00"),
            listOf(adt(1, "100.00"), adt(2, "50.03"), adt(3, "10.00", "9.98")), BigDecimal("0.10")).calcular()
        val porDoc = r.downPayments.associate { it.docEntry to it.grossAmountToDraw }
        Assertions.assertEquals(0, BigDecimal("100.00").compareTo(porDoc[1]))
        Assertions.assertEquals(0, BigDecimal("50.03").compareTo(porDoc[2]))
        Assertions.assertEquals(0, BigDecimal("0.02").compareTo(porDoc[3]))
        Assertions.assertEquals(0, BigDecimal("0.05").compareTo(r.sobra))
    }

    @Test
    fun `nota nao coberta nao absorve nada`() {
        val r = ApropriacaoAdiantamento(nota("100.00"), listOf(adt(1, "99.95")), BigDecimal("0.10")).calcular()
        Assertions.assertEquals(0, BigDecimal("0.05").compareTo(r.diferenca))
        Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(r.sobra))
    }

    @Test
    fun `fracao abaixo do centavo nao vira sobra`() {
        val r = ApropriacaoAdiantamento(nota("100.00"), listOf(adt(1, "100.005")), BigDecimal("0.10")).calcular()
        Assertions.assertEquals(0, BigDecimal("100.00").compareTo(r.downPayments.single().grossAmountToDraw))
        Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(r.sobra))
    }
}
