package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.kotlin.*
import java.math.BigDecimal

class ParametrosFiscaisDevolucaoSapTest {
    private val odbc = mock<OdbcClient>()
    private val resolver = ParametrosFiscaisDevolucaoSap(odbc, true)
    private val nota = Invoice("C1", null, listOf(), "4").also { it.docEntry = 10; it.docNum = "20" }

    private fun linha(numero: Int = 0, vararg campos: Pair<String, Any?>) = mapOf<String, Any?>(
        "BPLId" to 4, "Model" to "39", "DocDate" to "2026-03-02T00:00", "AtcEntry" to null, "LineNum" to numero,
        "Quantity" to "370.000000", "Usage" to 9, "TaxCode" to "5101-007", "CFOPCode" to "5102",
        "U_preco_negociado" to "50.000000", "U_preco_base" to "48.000000", "CfopIn" to "1202") + campos

    private fun frete(vararg campos: Pair<String, Any?>) = mapOf<String, Any?>(
        "LineNum" to 0, "ExpnsCode" to 1, "LineTotal" to "2664.000000", "U_frete_negociado" to null) + campos

    private fun sap(linhas: List<Map<String, Any?>> = listOf(linha()), despesas: List<Map<String, Any?>> = listOf(),
                    sequencias: List<Map<String, Any?>> = listOf(mapOf("SeqCode" to 48, "SeriesStr" to "1")),
                    devolvido: Map<Int, String> = mapOf(), freteDevolvido: String = "0", freteNegociadoDevolvido: String = freteDevolvido,
                    deLinha: List<Map<String, Any?>> = listOf(), deLinhaDevolvido: List<Map<String, Any?>> = listOf()) {
        whenever(odbc.consultar(any(), any(), any())).thenAnswer {
            val sql = it.getArgument<String>(0)
            when {
                "FROM INV2" in sql -> QueryResponse(rows = deLinha)
                "FROM RIN2" in sql -> QueryResponse(rows = deLinhaDevolvido)
                "FROM RIN3" in sql -> QueryResponse(rows = listOf(mapOf("Lancado" to freteDevolvido, "Negociado" to freteNegociadoDevolvido)))
                "FROM RIN1" in sql -> QueryResponse(rows = devolvido.map { (l, q) -> mapOf("BaseLine" to l, "Devolvido" to q) })
                "FROM INV3" in sql -> QueryResponse(rows = despesas)
                "FROM NFN2" in sql -> QueryResponse(rows = sequencias)
                "JOIN INV1" in sql -> QueryResponse(rows = linhas)
                else -> error("unexpected SQL: $sql")
            }
        }
    }

    private fun orin(linha: Int, quantidade: String) = Product("A", quantidade, "").apply { BaseType = 13; BaseEntry = 10; BaseLine = linha }

    private fun recusa(trecho: String, vararg selecao: Product = arrayOf(orin(0, "1"))) {
        val fiscal = resolver.resolver(nota, selecao.toList())
        assertEquals("PENDENTE", fiscal.status)
        assertEquals("FISCAL_PENDENTE", fiscal.bloqueios.single().codigo)
        assertTrue(trecho in fiscal.bloqueios.single().mensagem, fiscal.bloqueios.single().mensagem)
    }

    @ParameterizedTest
    @CsvSource("2,5101,5101-025,1201,500.05", "2,6101,6101-001,2201,500.05", "4,5102,5101-007,1202,", "4,5109,5109-004,1203,",
        "4,6102,6102-006,2202,", "11,5102,5101-021,1202,")
    fun `mapped combinations are ready`(filial: Int, cfop: String, imposto: String, retorno: String, deposito: String?) {
        sap(listOf(linha(0, "BPLId" to filial, "CFOPCode" to cfop, "TaxCode" to imposto, "CfopIn" to retorno)))
        val fiscal = resolver.resolver(nota, listOf(orin(0, "10")))
        assertEquals("PRONTO", fiscal.status, fiscal.bloqueios.toString())
        assertTrue(fiscal.bloqueios.isEmpty())
        assertEquals(LinhaFiscalDevolucao(0, 9, retorno, BigDecimal("50.000000"), BigDecimal("48.000000"), deposito), fiscal.linhas.single())
        assertEquals("DEVOLUÇÃO DE VENDA DE PRODUÇÃO DO ESTABELECIMENTO", fiscal.naturezaOperacao)
        assertEquals(10, fiscal.notaReferenciada)
        assertEquals(listOf(48, 1, "39"), listOf(fiscal.sequencia, fiscal.serie, fiscal.modelo))
        assertNull(fiscal.frete); assertNull(fiscal.anexo)
    }

    @ParameterizedTest
    @CsvSource("BPLId,17,filial 17", "Model,54,modelo 54", "DocDate,2025-12-31T00:00,anterior a 2026", "Usage,16,utilização 16",
        "CFOPCode,6108,CFOP 6108", "TaxCode,5101-025,imposto 5101-025", "CfopIn,1949,gera CFOP 1949")
    fun `anything without evidence is refused with the reason`(campo: String, valor: String, trecho: String) {
        sap(listOf(linha(0, campo to valor)))
        recusa(trecho)
    }

    @Test fun `6108 is refused on branch 2`() {
        sap(listOf(linha(0, "BPLId" to 2, "CFOPCode" to "6108", "TaxCode" to "6108-002", "CfopIn" to "2201")))
        recusa("CFOP 6108")
    }

    @Test fun `null fiscal fields are refused, not read as text`() {
        sap(listOf(linha(0, "CFOPCode" to null))); recusa("CFOP vazio")
        sap(listOf(linha(0, "Usage" to null))); recusa("utilização vazia")
        sap(listOf(linha(0, "CfopIn" to null))); recusa("gera CFOP vazio")
    }

    @Test fun `only the selected lines are checked, and all of them without a selection`() {
        sap(listOf(linha(0), linha(1, "Usage" to 16)))
        assertEquals("PRONTO", resolver.resolver(nota, listOf(orin(0, "1"))).status)
        recusa("utilização 16", orin(1, "1"))
        recusa("utilização 16", *arrayOf())
    }

    @Test fun `branch needs exactly one default sequence`() {
        sap(sequencias = listOf()); recusa("0 sequências")
        sap(sequencias = listOf(mapOf("SeqCode" to 48, "SeriesStr" to "1"), mapOf("SeqCode" to 26, "SeriesStr" to "0"))); recusa("2 sequências")
    }

    @Test fun `partial freight matches the production return of 210 out of 370`() {
        sap(despesas = listOf(frete()))
        assertEquals(FreteFiscalDevolucao(1, 0, BigDecimal("1512.00"), null), resolver.resolver(nota, listOf(orin(0, "210"))).frete)
        assertEquals(BigDecimal("2664.00"), resolver.resolver(nota, listOf(orin(0, "370"))).frete!!.valor)
        assertNull(resolver.resolver(nota, listOf()).frete)
    }

    @Test fun `freight is shared by negotiated value and rounds half down like the SAP validation`() {
        // invoice 100 + 300 = 400; returning line 1 is 3/4 of the freight
        sap(listOf(linha(0, "Quantity" to "10", "U_preco_negociado" to "10"), linha(1, "Quantity" to "10", "U_preco_negociado" to "30")),
            listOf(frete("LineTotal" to "120", "U_frete_negociado" to "100", "LineNum" to 3)))
        assertEquals(FreteFiscalDevolucao(1, 3, BigDecimal("90.00"), BigDecimal("75.00")), resolver.resolver(nota, listOf(orin(1, "10"))).frete)
        // 0.25 x 1/2 = 0.125 -> 0.12
        sap(listOf(linha(0, "Quantity" to "2")), listOf(frete("LineTotal" to "0.25")))
        assertEquals(BigDecimal("0.12"), resolver.resolver(nota, listOf(orin(0, "1"))).frete!!.valor)
    }

    /** Posts the returns one after the other and gives the freight of each. */
    private fun sequencia(total: String, frete: String, vararg partes: String): List<BigDecimal> {
        var quantidade = BigDecimal.ZERO; var devolvido = BigDecimal.ZERO
        return partes.map { parte ->
            sap(listOf(linha(0, "Quantity" to total)), listOf(frete("LineTotal" to frete, "U_frete_negociado" to frete)),
                devolvido = mapOf(0 to quantidade.toPlainString()), freteDevolvido = devolvido.toPlainString())
            val parcela = resolver.resolver(nota, listOf(orin(0, parte))).frete!!
            assertEquals(parcela.valor, parcela.negociado)
            quantidade += parte.toBigDecimal(); devolvido += parcela.valor
            val sozinha = frete.toBigDecimal().multiply(parte.toBigDecimal()).divide(total.toBigDecimal(), 2, java.math.RoundingMode.HALF_DOWN)
            assertTrue((sozinha - parcela.valor).abs() <= BigDecimal("0.01"), "SAP would refuse ${parcela.valor} against $sozinha")
            assertTrue(devolvido <= frete.toBigDecimal())
            parcela.valor
        }
    }
    private fun valores(vararg v: String) = v.map { BigDecimal(it) }

    @Test fun `partial freights add up to the invoice freight`() {
        assertEquals(valores("6.86", "6.85", "54.86"), sequencia("10", "68.57", "1", "1", "8")) // alone: 68.58
        assertEquals(valores("34.28", "34.29"), sequencia("10", "68.57", "5", "5")) // alone: 68.56
        assertEquals(valores("33.33", "33.34", "33.33"), sequencia("3", "100", "1", "1", "1"))
        assertEquals(valores("651.00", "70.00", "1379.00"), sequencia("300", "2100", "93", "10", "197"))
        listOf("0.01", "0.05", "68.57", "100", "1234.56").forEach { frete ->
            var soma = BigDecimal.ZERO; var feito = 0
            listOf(1, 2, 3, 5, 7, 11, 8).forEach { q ->
                sap(listOf(linha(0, "Quantity" to "37")), listOf(frete("LineTotal" to frete)), devolvido = mapOf(0 to "$feito"), freteDevolvido = "$soma")
                soma += resolver.resolver(nota, listOf(orin(0, "$q"))).frete?.valor ?: BigDecimal.ZERO; feito += q
            }
            assertEquals(0, frete.toBigDecimal().compareTo(soma), "freight $frete gave $soma")
        }
    }

    private fun fl(linha: Int, grupo: Int, valor: String, codigo: Int = 1) =
        mapOf<String, Any?>("LineNum" to linha, "GroupNum" to grupo, "ExpnsCode" to codigo, "LineTotal" to valor)
    private fun fld(linha: Int, grupo: Int, valor: String) = mapOf<String, Any?>("BaseLine" to linha, "BaseGroup" to grupo, "Devolvido" to valor)

    @Test fun `line freight returns by the quantity of its own line, linked to the invoice expense`() {
        val nf = listOf(linha(0, "Quantity" to "10"), linha(1, "Quantity" to "4", "U_preco_negociado" to "0"))
        sap(nf, deLinha = listOf(fl(0, 0, "50"), fl(1, 2, "10")))
        val fiscal = resolver.resolver(nota, listOf(orin(0, "3"), orin(1, "4")))
        assertEquals("PRONTO", fiscal.status, fiscal.bloqueios.toString())
        assertNull(fiscal.frete)
        assertEquals(listOf(DespesaLinhaDevolucao(1, 0, BigDecimal("15.00"))), fiscal.linhas[0].despesas)
        assertEquals(listOf(DespesaLinhaDevolucao(1, 2, BigDecimal("10.00"))), fiscal.linhas[1].despesas)
        assertTrue(resolver.resolver(nota, listOf()).linhas.all { it.despesas.isEmpty() })
    }

    @Test fun `line freight and header freight go back side by side`() {
        sap(listOf(linha(0, "Quantity" to "10")), listOf(frete("LineTotal" to "100")), deLinha = listOf(fl(0, 0, "20")))
        val fiscal = resolver.resolver(nota, listOf(orin(0, "5")))
        assertEquals(BigDecimal("50.00"), fiscal.frete!!.valor)
        assertEquals(BigDecimal("10.00"), fiscal.linhas.single().despesas.single().valor)
    }

    @Test fun `partial line freights add up to the line freight`() {
        var feito = 0; var soma = BigDecimal.ZERO
        val valores = listOf(1, 1, 8).map { q ->
            sap(listOf(linha(0, "Quantity" to "10")), devolvido = mapOf(0 to "$feito"), deLinha = listOf(fl(0, 0, "68.57")),
                deLinhaDevolvido = if (feito == 0) listOf() else listOf(fld(0, 0, "$soma")))
            resolver.resolver(nota, listOf(orin(0, "$q"))).linhas.single().despesas.single().valor.also { soma += it; feito += q }
        }
        assertEquals(valores("6.86", "6.85", "54.86"), valores)
    }

    @Test fun `line freight that cannot be tied to the invoice is refused`() {
        sap(deLinha = listOf(fl(0, 0, "10", codigo = 3))); recusa("não é frete")
        sap(deLinha = listOf(fl(0, 0, "10")), deLinhaDevolvido = listOf(fld(0, -1, "2"))); recusa("sem vínculo")
    }

    @Test fun `no return query reads the contract`() {
        val pasta = java.nio.file.Path.of("src/main/resources/odbc")
        val consultas = java.nio.file.Files.list(pasta).use { l -> l.filter { it.fileName.toString().startsWith("devolucao-v2-") }.toList() }
        assertTrue(consultas.size >= 13)
        consultas.forEach { assertFalse("AR_CONTRATO_FUTURO" in java.nio.file.Files.readString(it) || "valorFrete" in java.nio.file.Files.readString(it), "$it") }
    }

    @Test fun `earlier return with other freight never makes the total exceed the invoice`() {
        val nf = listOf(linha(0, "Quantity" to "10")); val frete = listOf(frete("LineTotal" to "100"))
        sap(nf, frete, devolvido = mapOf(0 to "5"), freteDevolvido = "0") // earlier return without freight
        assertEquals(BigDecimal("50.00"), resolver.resolver(nota, listOf(orin(0, "5"))).frete!!.valor)
        sap(nf, frete, devolvido = mapOf(0 to "5"), freteDevolvido = "80"); recusa("não deixa saldo", orin(0, "5"))
    }

    @Test fun `freight that SAP cannot validate is refused`() {
        sap(listOf(linha(0), linha(1, "U_preco_negociado" to "0")), listOf(frete())); recusa("sem preço negociado")
        sap(despesas = listOf(frete("ExpnsCode" to 2))); recusa("além de um frete")
        sap(despesas = listOf(frete(), frete("LineNum" to 1))); recusa("além de um frete")
    }

    @Test fun `attachment of the invoice goes along`() {
        sap(listOf(linha(0, "AtcEntry" to 777)))
        assertEquals(777, resolver.resolver(nota, listOf(orin(0, "1"))).anexo)
    }

    @Test fun `query failure or inconsistent data blocks`() {
        whenever(odbc.consultar(any(), any(), any())).thenThrow(IllegalStateException("odbc")); recusa("Não foi possível conferir")
        sap(listOf()); recusa("Não foi possível conferir")
        sap(); recusa("Não foi possível conferir", orin(7, "1"))
        sap(listOf(linha() - "CfopIn")); recusa("Não foi possível conferir")
    }

    @Test fun `without the fiscal team approval the values are shown but blocked`() {
        sap()
        val fiscal = ParametrosFiscaisDevolucaoSap(odbc, false).resolver(nota, listOf(orin(0, "1")))
        assertEquals("PENDENTE", fiscal.status)
        assertEquals("FISCAL_PENDENTE", fiscal.bloqueios.single().codigo)
        assertEquals("1202", fiscal.linhas.single().cfop)
    }
}
