package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.StatusPagamentoBoleto
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

class AdiantamentoContratoServiceTest {
    private fun snapshot(cancelado: String = "N", devolvido: Int = 0, pago: String = "0",
                         apropriado: String = "0") = AdiantamentoContrato(
        1, 2, "2027-01-01", BigDecimal("100.00"), cancelado, "O",
        BigDecimal(pago), BigDecimal(apropriado), devolvido)

    @Test
    fun `classifica e calcula o valor considerado`() {
        val cases = listOf(
            snapshot(cancelado = "Y", devolvido = 1, pago = "20") to (ClasseAdiantamento.CANCELADO to "0"),
            snapshot(devolvido = 1) to (ClasseAdiantamento.DEVOLVIDO to "0"),
            snapshot(devolvido = 1, pago = "20") to (ClasseAdiantamento.DEVOLVIDO to "20"),
            snapshot(devolvido = 1, pago = "100") to (ClasseAdiantamento.DEVOLVIDO to "100"),
            snapshot(apropriado = "1") to (ClasseAdiantamento.APROPRIADO to "100.00"),
            snapshot(pago = "99.99") to (ClasseAdiantamento.PAGO to "100.00"),
            snapshot(pago = "20") to (ClasseAdiantamento.PARCIAL to "100.00"),
            snapshot() to (ClasseAdiantamento.ABERTO to "100.00"),
        )
        cases.forEach { (row, expected) ->
            assertEquals(expected.first, row.classe())
            assertEquals(0, row.valorConsiderado().compareTo(BigDecimal(expected.second)))
        }
    }

    @Test
    fun `credito de devolucao nao conta de novo no contrato e continua disponivel para apropriar`() {
        fun credito(apropriado: String = "0", status: String = "C") = AdiantamentoContrato(9, 9, "2027-01-01", BigDecimal("30.00"), "N", status,
            BigDecimal.ZERO, BigDecimal(apropriado), 0, CreditoDevolucao = 1)
        for (c in listOf(credito(), credito("10"), credito(status = "O"))) assertEquals(0, c.valorConsiderado().signum())
        assertEquals(listOf(ClasseAdiantamento.PAGO, ClasseAdiantamento.APROPRIADO), listOf(credito().classe(), credito("10").classe()))
        assertEquals(listOf("30.00", "20.00", "0"), listOf(credito(), credito("10"), credito(status = "O")).map { it.disponivel().toPlainString() })
    }

    @Test
    fun `le a projecao da consulta do service layer`() {
        val page = OData(linkedMapOf("value" to """[{"DocEntry":1,"DocNum":2,"DocDueDate":"2027-01-01","DocTotal":100.00,"Cancelado":"N","DocStatus":"O","Pago":20.00,"Apropriado":0,"Devolvido":0}]"""))
        assertEquals(ClasseAdiantamento.PARCIAL, page.tryGetValues<AdiantamentoContrato>().single().classe())
    }

    @Test
    fun `prazo conta da primeira emissao do portal, achada pelo texto do adiantamento, e da criacao quando nao houve`() {
        val contrato = br.andrew.sap.model.self.vendafutura.Contrato(10, "C1", mutableListOf(), 1, "Cliente", 1)
            .also { it.DocEntry = 551; it.U_dataCriacao = "2026-08-27" }
        fun inicio(data: String?): String {
            val odbc = mock<OdbcClient> {
                on { consultar(org.mockito.kotlin.argThat { contains("\"Comments\" = :texto") && !substringAfter("SELECT").contains("U_venda_futura") },
                    eq(mapOf("cliente" to "C1", "texto" to "Fatura de adiantamento venda futura. Contrato 551")), any()) } doReturn
                    QueryResponse(rows = listOf(mapOf("Data" to data)))
            }
            return AdiantamentoContratoService(odbc).inicioDaCondicao(contrato).toString()
        }
        assertEquals("2026-09-09", inicio("2026-09-09T00:00"))
        assertEquals("2026-08-27", inicio(null))
    }

    @Test
    fun `le a linha do sap-odbc`() {
        val odbc = mock<OdbcClient> {
            on { consultar(any(), eq(mapOf("idContrato" to 7)), any()) } doReturn
                QueryResponse(rows = listOf(mapOf("DocEntry" to 1, "DocNum" to 2, "DocDueDate" to "2027-01-01T00:00",
                    "DocTotal" to "100.00", "Cancelado" to "N", "DocStatus" to "O", "Pago" to "20.00", "Apropriado" to "0", "Devolvido" to 0,
                    "PagamentosInvalidos" to 0, "ApropriacoesInvalidas" to 0, "CreditoDevolucao" to 1),
                    mapOf("DocEntry" to 1, "DocNum" to 2, "DocDueDate" to "2027-01-01T00:00",
                    "DocTotal" to "100.00", "Cancelado" to "N", "DocStatus" to "O", "Pago" to "20.00", "Apropriado" to "0", "Devolvido" to 0,
                    "PagamentosInvalidos" to 0, "ApropriacoesInvalidas" to 0, "CreditoDevolucao" to 0)))
        }
        val (credito, adiantamento) = AdiantamentoContratoService(odbc).classificar(7)
        assertTrue(credito.ehCreditoDevolucao && !adiantamento.ehCreditoDevolucao)
        assertEquals(ClasseAdiantamento.PARCIAL, adiantamento.classe())
        assertEquals(java.time.LocalDate.of(2027, 1, 1), adiantamento.vencimento())
    }

    @Test
    fun `PIX valido ou sem data avisa que o pagamento vai para a conferencia manual, vencido nao`() {
        val daqui = java.time.OffsetDateTime.now().plusDays(3).withHour(23).withMinute(59)
        fun linha(doc: Int, ate: String?, vence: String? = null) = mapOf("DocEntry" to doc, "DocNum" to doc + 100, "U_pix_reference" to "r$doc",
            "U_pix_consultar_ate" to ate, "U_pix_due_date" to vence)
        val odbc = mock<OdbcClient> { on { consultar(any(), eq(mapOf("contrato" to 7, "docEntries" to listOf(1, 2, 3, 4))), any()) } doReturn QueryResponse(rows = listOf(
            linha(1, daqui.toString()), linha(2, "2026-01-10T23:59:59-04:00"), linha(3, null), linha(4, null, "2099-01-31T00:00"))) }
        val service = AdiantamentoContratoService(odbc)
        assertEquals(listOf(101, 103, 104).map { "O PIX do adiantamento Nº $it ainda está válido; se o cliente pagar, o pagamento vai para a conferência manual." },
            service.avisosDoPix(7, listOf(1, 2, 3, 4)))
        assertEquals(emptyList<String>(), service.avisosDoPix(7, emptyList()))
    }

    private fun linhaAba(entry: Int, parcela: Int?, vararg outros: Pair<String, Any?>) = mapOf("DocEntry" to entry, "DocNum" to entry + 1000,
        "DocDueDate" to "2027-01-01T00:00", "DocTotal" to "1200", "Cancelado" to "N", "DocStatus" to "O", "Pago" to "400.50", "Apropriado" to "100",
        "Devolvido" to 0, "PagamentosInvalidos" to 0, "ApropriacoesInvalidas" to 0, "PaidToDate" to "400.5", "Recebimento" to 77, "Devolucao" to null,
        "InstallmentId" to parcela, "ParcelaVencimento" to parcela?.let { "2027-0$it-15T00:00" }, "ParcelaTotal" to parcela?.let { "600.25" }) + outros

    private fun boletos(vararg linhas: Map<String, Any?>) = AdiantamentoContratoService(mock<OdbcClient> {
        on { consultar(any(), eq(mapOf("idContrato" to 7)), any()) } doReturn QueryResponse(rows = linhas.toList())
    }).boletos(7)

    @Test
    fun `aba traz um boleto por parcela, com status, uso e PIX`() {
        val (um, dois) = boletos(linhaAba(1, 1, "U_pix_reference" to "ref", "U_pix_textContent" to "texto", "U_QrCodePix" to "qr", "U_pix_link" to "link",
            "U_pix_consultar_ate" to "2027-01-15T23:59:59-04:00", "U_pix_proxima_consulta_em" to "2027-01-10T08:00:00-04:00"), linhaAba(1, 2))
        assertEquals(listOf(1, "1001", "2027-01-15", "1200.0", "O", 400.5, StatusPagamentoBoleto.PARCIAL, "77", null, 1, 600.25, 600.25, 0.0), um.run {
            listOf(DocEntry, DocNum, DocDueDate, DocTotal, DocStatus, PaidToDate, StatusPagamento, recebimento, devolucao, InstallmentId, ValorTitulo, ValorTotal, JurosValor) })
        assertEquals(listOf("ref", "texto", "qr", "link", "2027-01-15T23:59:59-04:00", "2027-01-15T23:59:59-04:00", "2027-01-10T08:00:00-04:00"), um.run {
            listOf(U_pix_reference, U_pix_textContent, U_QrCodePix, U_pix_link, U_pix_consultar_ate, U_pix_due_date, U_pix_proxima_consulta_em) })
        assertEquals(listOf(2, "2027-02-15", null, BigDecimal("100"), BigDecimal("300.50")),
            dois.run { listOf(InstallmentId, DocDueDate, U_pix_reference, ValorUsado, ValorDisponivel) })
    }

    @Test
    fun `aba - devolvido, quitado por credito e sem parcela`() {
        val (devolvido, credito, semParcela) = boletos(linhaAba(1, 1, "Devolucao" to 90, "Devolvido" to 1, "DocStatus" to "C"),
            linhaAba(2, 1, "Recebimento" to null, "PaidToDate" to "0", "Pago" to "0", "DocStatus" to "C"), linhaAba(3, null))
        assertEquals(StatusPagamentoBoleto.DEVOLVIDO to "90", devolvido.StatusPagamento to devolvido.devolucao)
        assertEquals(StatusPagamentoBoleto.CREDITO_DEVOLUCAO, credito.StatusPagamento)
        assertEquals(listOf(null, "2027-01-01", 1200.0), semParcela.run { listOf(InstallmentId, DocDueDate, ValorTitulo) })
    }

    @Test
    fun `aba abre sem usado e disponivel quando um valor e invalido`() {
        val boletos = boletos(linhaAba(1, 1), linhaAba(2, 1, "ApropriacoesInvalidas" to 1))
        assertEquals(listOf(1, 2), boletos.map { it.DocEntry })
        assertTrue(boletos.all { it.ValorUsado == null && it.ValorDisponivel == null && it.StatusPagamento == StatusPagamentoBoleto.PARCIAL })
    }

    @Test
    fun `a consulta da aba calcula o uso como a da classificacao`() {
        fun colunas(arquivo: String) = br.andrew.sap.services.odbc.SqlResource.carregar("odbc/$arquivo.sql").replace(Regex("\\s+"), " ").substringAfter("SELECT ")
        assertTrue(colunas("adiantamentos-contrato-aba").startsWith(colunas("adiantamentos-contrato-classificacao").substringBefore(" FROM \"ODPI\"")))
    }

    @Test
    fun `consulta soma apenas recebimentos ativos de adiantamentos`() = listOf("classificacao", "aba").forEach { nome ->
        val sql = requireNotNull(javaClass.getResource("/odbc/adiantamentos-contrato-$nome.sql")).readText()
        assertTrue(sql.contains("SUM(L.\"SumApplied\")"))
        assertTrue(sql.contains("P.\"Canceled\" = 'N'"))
        assertTrue(sql.contains("L.\"InvType\" = '203'"))
        assertTrue(sql.contains("P.\"DocEntry\" = L.\"DocNum\""))
        assertTrue(sql.contains("P.\"DocEntry\" = D.\"DocEntry\""))
    }

    @Test
    fun `pagamento ativo sem valor nao permite calcular saldo`() {
        assertThrows<IllegalArgumentException> { snapshot().copy(PagamentosInvalidos = 1) }
        assertThrows<IllegalArgumentException> { snapshot().copy(ApropriacoesInvalidas = 1) }
    }
}
