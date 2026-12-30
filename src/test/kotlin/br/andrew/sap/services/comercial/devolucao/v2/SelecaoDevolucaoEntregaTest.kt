package br.andrew.sap.services.comercial.devolucao.v2

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class SelecaoDevolucaoEntregaTest {
    private fun n(value: String) = BigDecimal(value)
    private val itens = ItensDevolucao(1, 2, "3", "v1", listOf(
        LinhaDisponivelDevolucao(3, "A", null, null, true, n("5"), n("0"), n("5"), n("10"),
            listOf(LoteDisponivelDevolucao("X", n("2"), n("0"), n("2")),
                LoteDisponivelDevolucao("Y", n("3"), n("0"), n("3")))),
        LinhaDisponivelDevolucao(7, "A", null, null, false, n("4"), n("0"), n("4"), n("4"), emptyList()),
    ), emptyList())
    private val primeira = LinhaPedidoDevolucao(3, "A", n("3"),
        listOf(LotePedidoDevolucao("Y", n("2")), LotePedidoDevolucao("X", n("1"))))
    private val segunda = LinhaPedidoDevolucao(7, "A", n("1"), emptyList())
    private val validador = SelecaoDevolucaoEntrega()

    @Test fun `sparse invoice lines use ORIN positions and canonical ordering`() {
        val a = validador.validar(itens, PedidoDevolucaoEntrega("12345678", listOf(segunda, primeira)), 3)
        val b = validador.validar(itens, PedidoDevolucaoEntrega("12345678", listOf(primeira.copy(lotes = primeira.lotes.reversed()), segunda)), 3)
        assertEquals(a.assinaturaSelecao, b.assinaturaSelecao)
        assertEquals(listOf(3, 7), a.linhasOrin.map { it.BaseLine })
        assertEquals(listOf(0, 0), a.linhasOrin[0].BatchNumbers.map { it.BaseLineNumber })
        assertEquals(listOf("X", "Y"), a.linhasOrin[0].BatchNumbers.map { it.BatchNumber })
        val json = br.andrew.sap.infrastructure.odata.OData().mapper.writeValueAsString(a.linhasOrin)
        assertFalse(json.contains("\"UnitPrice\""), json)
        assertTrue(a.bloqueios.any { it.codigo == "ESTIMATIVA_INCOMPLETA" })
    }

    @Test fun `rejects duplicates, unknown batches, wrong item, excess precision and balances`() {
        val invalidas = listOf(
            listOf(primeira, primeira),
            listOf(primeira.copy(item = "B")),
            listOf(primeira.copy(quantidade = n("3.0001"))),
            listOf(primeira.copy(lotes = listOf(LotePedidoDevolucao("Z", n("3"))))),
            listOf(primeira.copy(lotes = listOf(LotePedidoDevolucao("X", n("3"))))),
            listOf(primeira.copy(lotes = listOf(LotePedidoDevolucao("X", n("1"))))),
            listOf(segunda.copy(lotes = listOf(LotePedidoDevolucao("X", n("1"))))),
        )
        invalidas.forEach { linhas ->
            assertThrows(IllegalArgumentException::class.java) {
                validador.validar(itens, PedidoDevolucaoEntrega("12345678", linhas), 3)
            }
        }
    }

    /** HMG NF 152217 line 0: 40 units, LineTotal 2762.12, line freight 640, DocTotal 2877.32 (ICMS desonerado 524.80). */
    private val nf152217 = ItensDevolucao(394, 152217, "68037", "v", listOf(
        LinhaDisponivelDevolucao(0, "PAC0000302", null, null, true, n("40"), n("22"), n("18"), n("69.053000"),
            listOf(LoteDisponivelDevolucao("S14007033", n("40"), n("22"), n("18"))))),
        emptyList(), BaseValoresDevolucao(2, n("640"), n("0"), n("-524.80"),
            listOf(ValorLinhaDevolucao(0, n("2762.12"), n("640.00"), n("-524.80")))))

    private fun devolver(qtd: String) = validador.validar(nf152217.copy(linhas = nf152217.linhas.map { it.copy(devolvido = n("0"), disponivel = n("40"), lotes = it.lotes.map { l -> l.copy(devolvido = n("0"), disponivel = n("40")) }) }),
        PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0, "PAC0000302", n(qtd),
            listOf(LotePedidoDevolucao("S14007033", n(qtd)))))), 4)

    @Test fun `estimate reproduces the DocTotal of the HMG partial ORIN 143787`() {
        val a = devolver("22")
        assertEquals(n("1519.17"), a.valorMercadoria)
        assertEquals(n("352.00"), a.valorFrete)
        assertEquals(n("1582.53"), a.valorDevolucaoEstimado)
        assertTrue(a.bloqueios.isEmpty())
        assertTrue(a.avisos.single().startsWith("Tributos e desonerações"))
    }

    @Test fun `estimate is exposed without blocking and missing inputs block`() {
        val b = validador.validar(nf152217, PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0, "PAC0000302", n("18"),
            listOf(LotePedidoDevolucao("S14007033", n("18")))))), 4)
        assertEquals(n("1242.95"), b.valorMercadoria)
        assertEquals(n("288.00"), b.valorFrete)
        assertEquals(n("1294.79"), b.valorDevolucaoEstimado)
        assertEquals(0, b.linhasOrin.single().BatchNumbers.single().BaseLineNumber)
        val semBase = validador.validar(nf152217.copy(valores = null), PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0,
            "PAC0000302", n("18"), listOf(LotePedidoDevolucao("S14007033", n("18")))))), 4)
        assertTrue(semBase.bloqueios.any { it.codigo == "ESTIMATIVA_INCOMPLETA" })
    }

    @Test fun `a line without freight notes that its freight estimate is zero`() {
        val semFrete = nf152217.copy(valores = nf152217.valores!!.copy(ajusteTributos = n("0"),
            linhas = listOf(ValorLinhaDevolucao(0, n("2762.12"), n("0"), n("0")))))
        val c = validador.validar(semFrete, PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0, "PAC0000302", n("18"),
            listOf(LotePedidoDevolucao("S14007033", n("18")))))), 4)
        assertEquals(n("0.00"), c.valorFrete)
        assertEquals(listOf("A linha 0 não carrega frete na nota; o frete estimado dela é zero."), c.avisos)
    }

    @Test fun `the freight that will be sent replaces the estimate in the freight and in the total`() {
        val a = devolver("22")
        val pronto = ParametrosFiscais("PRONTO", linhas = listOf(LinhaFiscalDevolucao(0, 9, "1202",
            despesas = listOf(DespesaLinhaDevolucao(1, 0, n("1.50"))))), frete = FreteFiscalDevolucao(1, 0, n("351.99"), null))
        val b = validador.comFreteEnviado(a, pronto)
        assertEquals(n("353.49"), b.valorFrete)
        assertEquals(n("1584.02"), b.valorDevolucaoEstimado)
        assertEquals(a.valorMercadoria, b.valorMercadoria)
        assertEquals(a.assinaturaSelecao, b.assinaturaSelecao)
        assertEquals(a, validador.comFreteEnviado(a, pronto.copy(status = "PENDENTE")))
        val incompleta = a.copy(bloqueios = listOf(Bloqueio("ESTIMATIVA_INCOMPLETA", "x")))
        assertEquals(incompleta, validador.comFreteEnviado(incompleta, pronto))
    }

    @Test fun `the zero freight notice goes away when the return does carry freight`() {
        val aviso = "A linha 0 não carrega frete na nota; o frete estimado dela é zero."
        val a = devolver("22").copy(avisos = listOf(aviso))
        val fiscal = ParametrosFiscais("PRONTO", frete = FreteFiscalDevolucao(1, 0, n("10.00"), null))
        assertFalse(aviso in validador.comFreteEnviado(a, fiscal).avisos)
        assertTrue(aviso in validador.comFreteEnviado(a, fiscal.copy(frete = null)).avisos)
    }

    @Test fun `header freight blocks until HMG proves the ORIN carries it`() {
        val comCabecalho = nf152217.copy(valores = nf152217.valores!!.copy(freteSemLinha = n("100.00")))
        val d = validador.validar(comCabecalho, PedidoDevolucaoEntrega("12345678", listOf(LinhaPedidoDevolucao(0, "PAC0000302", n("18"),
            listOf(LotePedidoDevolucao("S14007033", n("18")))))), 4)
        assertTrue(d.bloqueios.any { it.codigo == "FRETE_CABECALHO_NAO_VALIDADO" }, d.bloqueios.toString())
    }

    /** One invoice line and the deduction rate of its merchandise and freight. */
    private class Nota(val quantidade: BigDecimal, preco: String, desconto: String, taxa: String = "0", val frete: BigDecimal = BigDecimal.ZERO) {
        val taxa: BigDecimal = BigDecimal(taxa).movePointLeft(2)
        val preco: BigDecimal = BigDecimal(preco).multiply(BigDecimal.ONE - BigDecimal(desconto).movePointLeft(2))
        fun mercadoria(q: BigDecimal): BigDecimal = preco.multiply(q).setScale(2, java.math.RoundingMode.HALF_UP)
        fun total(mercadoria: BigDecimal, frete: BigDecimal): BigDecimal = mercadoria + frete -
            mercadoria.multiply(taxa).setScale(2, java.math.RoundingMode.HALF_UP) - frete.multiply(taxa).setScale(2, java.math.RoundingMode.HALF_UP)
        val docTotal get() = total(mercadoria(quantidade), frete)
    }

    /** What SAP posts for each part: its own rounding, or the LineTotal sent. Checks preview == posted on every part. */
    private fun devolverEmPartes(nota: Nota, partes: List<BigDecimal>): List<BigDecimal> {
        var devolvido = BigDecimal.ZERO; var lancado = BigDecimal.ZERO; var freteDevolvido = BigDecimal.ZERO
        return partes.mapIndexed { i, parte ->
            val itens = ItensDevolucao(1, 2, "3", "v$i", listOf(LinhaDisponivelDevolucao(0, "A", null, null, false, nota.quantidade,
                devolvido, nota.quantidade - devolvido, nota.preco, emptyList())), emptyList(), BaseValoresDevolucao(2, nota.frete, n("0"),
                n("0"), listOf(ValorLinhaDevolucao(0, nota.mercadoria(nota.quantidade), nota.frete, n("0.00"), nota.preco, nota.taxa, nota.taxa))))
            // cumulative freight, as the resolver sends it
            val frete = nota.frete.multiply(devolvido + parte).divide(nota.quantidade, 2, java.math.RoundingMode.HALF_DOWN) - freteDevolvido
            val fiscal = ParametrosFiscais("PRONTO", frete = FreteFiscalDevolucao(1, 0, frete, null))
            val selecao = validador.fecharNota(validador.comFreteEnviado(validador.validar(itens, PedidoDevolucaoEntrega("12345678",
                listOf(LinhaPedidoDevolucao(0, "A", parte, emptyList()))), 4), fiscal), itens, nota.docTotal - lancado)
            assertTrue(selecao.bloqueios.isEmpty(), selecao.bloqueios.toString())
            val enviado = selecao.linhasOrin.single().LineTotal
            if (i < partes.lastIndex) assertNull(enviado, "only the return that closes the invoice sends LineTotal")
            val orin = nota.total(enviado?.let { BigDecimal.valueOf(it).setScale(2) } ?: nota.mercadoria(parte), frete)
            assertEquals(0, orin.compareTo(selecao.valorDevolucaoEstimado), "preview ${selecao.valorDevolucaoEstimado}, posted $orin")
            devolvido += parte; lancado += orin; freteDevolvido += frete
            orin
        }
    }

    /** The 5 invoice lines whose parts exceeded the line by R$ 0.01 in production: quantity, price, discount, line total, parts. */
    private val padroes = listOf(
        listOf("50", "166.25", "10", "7481.25", "15,35"),
        listOf("130", "130.625", "3", "16471.81", "44,86"),
        listOf("1500", "112.36", "2.6", "164157.96", "900,200,400"),
        listOf("50", "104.2936", "10", "4693.21", "25,25"),
        listOf("60", "92.5555", "0", "5553.33", "30,30"),
    )

    @Test fun `the last return absorbs the cent on the production patterns, with and without deduction and freight`() {
        padroes.forEach { (quantidade, preco, desconto, total, partes) ->
            val quantidades = partes.split(",").map { n(it) }
            val simples = Nota(n(quantidade), preco, desconto)
            assertEquals(n(total), simples.docTotal, "invoice $total")
            assertEquals(n("0.01"), quantidades.fold(BigDecimal.ZERO) { s, q -> s + simples.mercadoria(q) } - n(total), "pattern $total")
            (listOf("0" to "0", "19" to "0", "19.5" to "0", "19" to "222.37", "12" to "100")).forEach { (taxa, frete) ->
                val nota = Nota(n(quantidade), preco, desconto, taxa, n(frete))
                assertEquals(0, nota.docTotal.compareTo(devolverEmPartes(nota, quantidades).reduce(BigDecimal::add)), "$total $taxa $frete")
            }
        }
    }

    @Test fun `any split closes the invoice to the cent`() {
        val sorteio = java.util.Random(42)
        repeat(3000) {
            val quantidade = 3 + sorteio.nextInt(1500)
            val nota = Nota(n(quantidade.toString()), "%.4f".format(java.util.Locale.ROOT, 1 + sorteio.nextDouble() * 250), listOf("0", "2.6", "4.2907")[sorteio.nextInt(3)],
                listOf("0", "12", "19", "19.5")[sorteio.nextInt(4)], BigDecimal.valueOf(sorteio.nextInt(300000).toLong(), 2))
            val primeira = 1 + sorteio.nextInt(quantidade - 2); val segunda = 1 + sorteio.nextInt(quantidade - primeira - 1)
            val partes = listOf(primeira, segunda, quantidade - primeira - segunda).map { q -> n(q.toString()) }
            assertEquals(0, nota.docTotal.compareTo(devolverEmPartes(nota, partes).reduce(BigDecimal::add)))
        }
    }

    @Test fun `a return worth more than what is left is refused before posting`() {
        val itens = ItensDevolucao(1, 2, "3", "v", listOf(LinhaDisponivelDevolucao(0, "A", null, null, false, n("60"), n("30"), n("30"),
            n("92.5555"), emptyList())), emptyList(), BaseValoresDevolucao(2, n("0"), n("0"), n("0"),
            listOf(ValorLinhaDevolucao(0, n("5553.33"), n("0.00"), n("0.00"), n("92.5555"), n("0"), n("0")))))
        fun fechar(quantidade: String, saldo: String) = validador.fecharNota(validador.validar(itens, PedidoDevolucaoEntrega("12345678",
            listOf(LinhaPedidoDevolucao(0, "A", n(quantidade), emptyList()))), 4), itens, n(saldo))
        assertEquals(listOf("VALOR_ACIMA_DA_NOTA"), fechar("30", "2000.00").bloqueios.map { it.codigo })
        assertEquals(listOf("VALOR_ACIMA_DA_NOTA"), fechar("29", "2684.10").bloqueios.map { it.codigo })
        // an earlier return worth less: what is left stays on the invoice, as before
        fechar("30", "3000.00").let { assertTrue(it.bloqueios.isEmpty()); assertNull(it.linhasOrin.single().LineTotal) }
        fechar("30", "2776.66").let {
            assertEquals(2776.66, it.linhasOrin.single().LineTotal)
            assertEquals(n("2776.66"), it.valorMercadoria)
        }
    }
}
