package br.andrew.sap.services.logistica

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.logistica.DetalheNecessidade
import br.andrew.sap.model.logistica.TipoDocumentoNecessidade
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.odbc.SqlResource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import java.math.BigDecimal

class NecessidadeProducaoServiceTest {

    private val sqlDepositos = SqlResource.carregar("odbc/necessidade-producao-depositos.sql")
    private val sqlNecessidade = SqlResource.carregar("odbc/necessidade-producao.sql")
    private val sqlPedidos = SqlResource.carregar("odbc/necessidade-producao-pedidos.sql")
    private val sqlSemPrevisao = SqlResource.carregar("odbc/necessidade-producao-sem-previsao.sql")
    private val sqlEmProducao = SqlResource.carregar("odbc/necessidade-producao-em-producao.sql")
    private val sqlEmCarregamentoPedido = SqlResource.carregar("odbc/necessidade-producao-em-carregamento-pedido.sql")
    private val sqlEmCarregamentoNota = SqlResource.carregar("odbc/necessidade-producao-em-carregamento-nota.sql")

    private val depositos = listOf(
        deposito("500.01", 2, "120"),
        deposito("500.08", 2, "5"),
        deposito("501.06", 4, "30"),
        deposito("502.06", 11, "0"),
    )

    private fun deposito(whs: String, filial: Int, estoque: String) =
        mapOf("WhsCode" to whs, "WhsName" to "DEP $whs", "BPLId" to filial.toString(), "BPLName" to "F$filial", "Estoque" to estoque)

    private fun linha(item: String, estoque: String, pedido: String, vf: String = "0", sf: String = "0", prod: String = "0", carreg: String = "0") = mapOf(
        "ItemCode" to item, "ItemName" to "PRODUTO $item", "Grupo" to "PREMIUM", "Unidade" to "SACA 30KG",
        "Linha" to "premium", "LinhaNome" to "OX PREMIUM", "LinhaOrdem" to "4",
        "Estoque" to estoque, "Pedido" to pedido, "ContratoVendaFutura" to vf, "SimplesFaturamento" to sf,
        "EmProducao" to prod, "EmCarregamento" to carreg,
    )

    private val odbc = mock<OdbcClient> {
        on { consultar(eq(sqlDepositos), any(), any()) } doReturn QueryResponse(rows = depositos)
        on { consultar(eq(SqlResource.carregar("odbc/necessidade-producao-carregamento-metadados.sql")), any(), any()) } doReturn
            QueryResponse(rows = listOf(mapOf("Pedido" to "1", "Nota" to "1")))
        on { consultar(eq(sqlNecessidade), any(), any()) } doReturn QueryResponse(rows = listOf(
            linha("PAC0000072", "233", "225"),
            linha("PAC0000115", "870", "1445", vf = "1000", sf = "758", prod = "300", carreg = "90"),
            linha("PAC0000077", "168", "150"),
        ))
        on { consultar(eq(sqlPedidos), any(), any()) } doReturn QueryResponse(rows = listOf(
            documento("PEDIDO", 71746, saldo = "100", contrato = null),
            documento("PEDIDO", 72619, saldo = "5", contrato = "29"),
        ))
        on { consultar(eq(sqlSemPrevisao), argThat { this["tipo"] == "VENDA_FUTURA" }, any()) } doReturn QueryResponse(rows = listOf(
            documento("VENDA_FUTURA", 29, saldo = "30", contrato = "29", deposito = null),
        ))
        on { consultar(eq(sqlSemPrevisao), argThat { this["tipo"] == "SIMPLES_FATURAMENTO" }, any()) } doReturn QueryResponse(rows = listOf(
            documento("SIMPLES_FATURAMENTO", 9001, saldo = "1278", contrato = null),
        ))
        on { consultar(eq(sqlEmProducao), any(), any()) } doReturn QueryResponse(rows = listOf(
            documento("ORDEM_PRODUCAO", 500, saldo = "40", contrato = null),
            documento("ORDEM_PRODUCAO", 501, saldo = "60", contrato = null),
        ))
        on { consultar(eq(sqlEmCarregamentoPedido), any(), any()) } doReturn QueryResponse(rows = listOf(
            documento("PEDIDO", 71746, saldo = "20", contrato = null) + ("OrdemCarregamento" to "77"),
        ))
        on { consultar(eq(sqlEmCarregamentoNota), any(), any()) } doReturn QueryResponse(rows = listOf(
            documento("SIMPLES_FATURAMENTO", 9001, saldo = "70", contrato = null) + ("OrdemCarregamento" to "78"),
        ))
    }

    private fun documento(tipo: String, doc: Int, saldo: String, contrato: String?, deposito: String? = "500.01") = mapOf(
        "Tipo" to tipo, "DocEntry" to doc.toString(), "DocNum" to doc.toString(), "Data" to "2026-04-14",
        "Previsao" to null, "CardCode" to "CLI1", "CardName" to "CLIENTE", "BPLId" to "2", "BPLName" to "Matriz",
        "Deposito" to deposito, "Vendedor" to "Dulce", "ContratoVendaFutura" to contrato,
        "Quantidade" to "80", "Entregue" to "50", "EmPedido" to "0", "Saldo" to saldo,
    )

    private fun parametros(sql: String): Map<String, Any?> {
        val captor = argumentCaptor<Map<String, Any?>>()
        verify(odbc).consultar(eq(sql), captor.capture(), any())
        return captor.firstValue
    }

    private fun service(excluidos: List<String> = listOf("500.08"), utilizacoes: List<Int> = listOf(16)) =
        NecessidadeProducaoService(odbc, excluidos, utilizacoes)

    private fun parametrosDaNecessidade(): Map<String, Any?> {
        val captor = argumentCaptor<Map<String, Any?>>()
        verify(odbc).consultar(eq(sqlNecessidade), captor.capture(), any())
        return captor.firstValue
    }

    @Test
    fun `deposito excluido por configuracao nao aparece nem entra na soma`() {
        assertEquals(listOf("500.01", "501.06", "502.06"), service().depositos("PAC", "PAC9").map { it.whsCode })

        service().consultar("PAC", "PAC9", listOf(), listOf("500.01", "500.08"))

        assertEquals(listOf("500.01"), parametrosDaNecessidade()["depositos"])
    }

    @Test
    fun `filial recorta so a venda e nao limita os depositos do estoque`() {
        val resultado = service().consultar("PAC", "PAC9", listOf(11), listOf("500.01", "502.06"))

        val params = parametrosDaNecessidade()
        assertEquals(listOf("500.01", "502.06"), params["depositos"])
        assertEquals(listOf(11), params["filiais"])
        assertEquals(listOf(11), resultado.filiais)
    }

    @Test
    fun `sem filial marcada a venda soma todas as filiais com deposito, menos a filial zero`() {
        val fixture = depositos + deposito("teste", 0, "1")
        val odbcSemFilial = mock<OdbcClient> {
            on { consultar(eq(sqlDepositos), any(), any()) } doReturn QueryResponse(rows = fixture)
            on { consultar(eq(sqlNecessidade), any(), any()) } doReturn QueryResponse(rows = listOf())
        }
        val resultado = NecessidadeProducaoService(odbcSemFilial, listOf("500.08"), listOf(16))
            .consultar("PAC", "PAC9", listOf(), listOf())

        assertEquals(listOf(2, 4, 11), resultado.filiais)
        assertEquals(listOf("500.01", "501.06", "502.06", "teste"), resultado.depositos)
    }

    @Test
    fun `deposito fora da faixa ou filial desconhecida e recusado`() {
        val deposito = assertThrows<NecessidadeProducaoException> {
            service().consultar("PAC", "PAC9", listOf(), listOf("999.99"))
        }
        assertTrue(deposito.message.contains("Nenhum deposito"))

        val filial = assertThrows<NecessidadeProducaoException> {
            service().consultar("PAC", "PAC9", listOf(99), listOf())
        }
        assertTrue(filial.message.contains("Nenhuma filial"))
    }

    @Test
    fun `estoque vai pelo deposito e a venda pela filial do documento`() {
        assertTrue(sqlNecessidade.contains("estoque.\"WhsCode\" IN (:depositos)"))
        assertTrue(sqlNecessidade.contains("pedido.\"BPLId\" IN (:filiais)"))
        assertTrue(sqlNecessidade.contains("nota.\"BPLId\" IN (:filiais)"))
        assertTrue(sqlNecessidade.contains("contrato.\"U_filial\" IN (:filiais)"))
        assertEquals(2, Regex(":depositos").findAll(sqlNecessidade.lineSequence().filterNot { it.trim().startsWith("--") }.joinToString("\n")).count())
    }

    @Test
    fun `ordena por estoque menos pedido, menor primeiro, e le as colunas novas`() {
        val linhas = service().consultar("PAC", "PAC9", listOf(), listOf()).linhas

        assertEquals(listOf("PAC0000115", "PAC0000072", "PAC0000077"), linhas.map { it.itemCode })
        assertEquals(BigDecimal("-575"), linhas[0].saldoParaPedido)
        assertEquals(BigDecimal("758"), linhas[0].semPrevisao)
        assertEquals(BigDecimal("1000"), linhas[0].contratoVendaFutura)
        assertEquals(BigDecimal("300"), linhas[0].emProducao)
        assertEquals(BigDecimal("90"), linhas[0].emCarregamento)
        assertEquals("OX PREMIUM", linhas[0].linhaNome)
        assertEquals(4, linhas[0].linhaOrdem)
    }

    @Test
    fun `manda exatamente os binds que o sql usa - o sap-odbc recusa parametro sobrando`() {
        val placeholder = Regex("(?<!:):([A-Za-z][A-Za-z0-9_]*)")
        service().consultar("PAC", "PAC9", listOf(), listOf())

        val usados = placeholder.findAll(sqlNecessidade).map { it.groupValues[1] }.toSet()
        assertEquals(usados, parametrosDaNecessidade().keys)
        assertEquals(setOf("itemDe", "itemAte"), placeholder.findAll(sqlDepositos).map { it.groupValues[1] }.toSet())
    }

    @Test
    fun `sem utilizacao configurada o in nao vai vazio`() {
        service(utilizacoes = listOf()).consultar("PAC", "PAC9", listOf(), listOf())
        assertEquals(listOf(-1), parametrosDaNecessidade()["utilizacoes"])
    }

    @Test
    fun `faixa invertida e normalizada e faixa vazia e recusada`() {
        service().consultar(" pac9 ", "PAC", listOf(), listOf())
        val params = parametrosDaNecessidade()
        assertEquals("PAC", params["itemDe"])
        assertEquals("PAC9", params["itemAte"])

        assertThrows<NecessidadeProducaoException> { service().depositos("", "PAC9") }
    }

    @Test
    fun `detalhe do pedido usa o mesmo recorte de filiais do relatorio`() {
        val detalhe = service().detalhe(" pac0000252 ", DetalheNecessidade.PEDIDO, listOf(2))

        val params = parametros(sqlPedidos)
        assertEquals("PAC0000252", params["itemCode"])
        assertEquals(listOf(2), params["filiais"])
        assertEquals(listOf(16), params["utilizacoes"])
        assertEquals(listOf(71746, 72619), detalhe.documentos.map { it.docNum })
        assertEquals(29, detalhe.documentos[1].contratoVendaFutura)
        assertEquals(BigDecimal("105"), detalhe.total)
    }

    @Test
    fun `detalhe de contrato e de sem previsao sao as duas metades do mesmo sql`() {
        val contrato = service().detalhe("PAC0000252", DetalheNecessidade.CONTRATO, listOf())
        val params = parametros(sqlSemPrevisao)
        assertEquals(listOf(2, 4, 11), params["filiais"])
        assertEquals("VENDA_FUTURA", params["tipo"])
        assertEquals(listOf(TipoDocumentoNecessidade.VENDA_FUTURA), contrato.documentos.map { it.tipo })
        assertEquals(null, contrato.documentos[0].deposito)
        assertEquals(BigDecimal("30"), contrato.total)

        val semPrevisao = service().detalhe("PAC0000252", DetalheNecessidade.SEM_PREVISAO, listOf())
        assertEquals(listOf(TipoDocumentoNecessidade.SIMPLES_FATURAMENTO), semPrevisao.documentos.map { it.tipo })
        assertEquals(BigDecimal("1278"), semPrevisao.total)
        val tipos = argumentCaptor<Map<String, Any?>>().also { verify(odbc, org.mockito.kotlin.times(2)).consultar(eq(sqlSemPrevisao), it.capture(), any()) }
        assertEquals(listOf("VENDA_FUTURA", "SIMPLES_FATURAMENTO"), tipos.allValues.map { it["tipo"] })
    }

    @Test
    fun `sql de sem previsao filtra pelo tipo antes do limite de linhas, uma vez em cada metade`() {
        assertEquals(1, Regex("CAST\\(:tipo AS NVARCHAR\\(30\\)\\) = 'VENDA_FUTURA'").findAll(sqlSemPrevisao).count())
        assertEquals(1, Regex("CAST\\(:tipo AS NVARCHAR\\(30\\)\\) = 'SIMPLES_FATURAMENTO'").findAll(sqlSemPrevisao).count())
    }

    @Test
    fun `detalhe em producao nao depende da filial, nem quebra com filial sem venda`() {
        val detalhe = service().detalhe("PAC0000252", DetalheNecessidade.EM_PRODUCAO, listOf(99), listOf())

        assertEquals(listOf("500.01", "501.06", "502.06"), parametros(sqlEmProducao)["depositos"])
        assertEquals(listOf(500, 501), detalhe.documentos.map { it.docEntry })
    }

    @Test
    fun `detalhe em producao so recusa quando nenhum deposito serve`() {
        assertThrows<NecessidadeProducaoException> { service().detalhe("PAC1", DetalheNecessidade.EM_PRODUCAO, listOf(), listOf("999.99")) }
    }

    private val sqlMetadados = SqlResource.carregar("odbc/necessidade-producao-carregamento-metadados.sql")

    private class RelogioManual(var agora: java.time.Instant = java.time.Instant.parse("2026-12-09T12:00:00Z")) : java.time.Clock() {
        override fun getZone() = java.time.ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = agora
    }

    private fun odbcComMetadados(vararg respostas: Any): OdbcClient {
        var i = 0
        return mock {
            on { consultar(any(), any(), any()) } doReturn QueryResponse(rows = listOf())
            on { consultar(eq(sqlDepositos), any(), any()) } doReturn QueryResponse(rows = depositos)
            on { consultar(eq(sqlEmCarregamentoPedido), any(), any()) } doReturn QueryResponse(rows = listOf(
                documento("PEDIDO", 71746, saldo = "20", contrato = null) + ("OrdemCarregamento" to "77"),
            ))
            on { consultar(eq(sqlEmCarregamentoNota), any(), any()) } doReturn QueryResponse(rows = listOf(
                documento("SIMPLES_FATURAMENTO", 9001, saldo = "70", contrato = null) + ("OrdemCarregamento" to "78"),
            ))
            on { consultar(eq(sqlMetadados), any(), any()) } doAnswer {
                val r = respostas[minOf(i++, respostas.size - 1)]
                if (r is Throwable) throw r
                QueryResponse(rows = listOf(mapOf("Pedido" to r.toString().substring(0, 1), "Nota" to r.toString().substring(1, 2))))
            }
        }
    }

    private fun sqlUsado(odbc: OdbcClient): String {
        val captor = argumentCaptor<String>()
        verify(odbc, org.mockito.kotlin.atLeastOnce()).consultar(captor.capture(), any(), any())
        return captor.allValues.last { it.contains("EM_PRODUCAO AS") }
    }

    @Test
    fun `banco com as tabelas de carregamento usa o sql completo, com a flag de provisionamento desligada`() {
        // nenhuma flag participa da decisao: so o que o dicionario do SAP responde
        val o = odbcComMetadados("11")
        NecessidadeProducaoService(o, listOf("500.08"), listOf(16)).consultar("PAC", "PAC9", listOf(), listOf())
        assertEquals(sqlNecessidade, sqlUsado(o))
    }

    @Test
    fun `banco sem as tabelas usa a variante zerada que nao toca em carregamento`() {
        val o = odbcComMetadados("00")
        NecessidadeProducaoService(o, listOf("500.08"), listOf(16)).consultar("PAC", "PAC9", listOf(), listOf())
        val variante = sqlUsado(o)
        assertFalse(variante.contains("ORD_CARREGAMENTO"))
        assertFalse(variante.contains("ORD_CRG_LINHA"))
        assertFalse(variante.contains("ALOCADO"))
        assertTrue(variante.contains("AS \"EmCarregamento\""))
        val placeholder = Regex("(?<!:):([A-Za-z][A-Za-z0-9_]*)")
        assertEquals(
            setOf("itemDe", "itemAte", "depositos", "filiais", "utilizacoes"),
            placeholder.findAll(variante).map { it.groupValues[1] }.toSet(),
        )
        assertTrue(sqlNecessidade.contains("ORD_CARREGAMENTO"))
    }

    @Test
    fun `detalhe em carregamento sem as tabelas vem vazio sem consultar`() {
        val o = odbcComMetadados("00")
        val detalhe = NecessidadeProducaoService(o, listOf("500.08"), listOf(16)).detalhe("PAC1", DetalheNecessidade.EM_CARREGAMENTO, listOf())
        assertEquals(listOf<Any>(), detalhe.documentos)
        verify(o, org.mockito.kotlin.never()).consultar(eq(sqlEmCarregamentoPedido), any(), any())
        verify(o, org.mockito.kotlin.never()).consultar(eq(sqlEmCarregamentoNota), any(), any())
    }

    @Test
    fun `sim e guardado ate reiniciar - a pergunta ao dicionario vai uma vez so`() {
        val o = odbcComMetadados("11")
        val relogio = RelogioManual()
        val s = NecessidadeProducaoService(o, listOf(), listOf(16), relogio)
        s.consultar("PAC", "PAC9", listOf(), listOf())
        relogio.agora = relogio.agora.plus(java.time.Duration.ofDays(2))
        s.consultar("PAC", "PAC9", listOf(), listOf())
        verify(o, org.mockito.kotlin.times(1)).consultar(eq(sqlMetadados), any(), any())
    }

    @Test
    fun `nao e guardado so por 5 minutos e depois pergunta de novo - quem provisiona depois e atendido`() {
        val o = odbcComMetadados("00", "11")
        val relogio = RelogioManual()
        val s = NecessidadeProducaoService(o, listOf(), listOf(16), relogio)
        s.consultar("PAC", "PAC9", listOf(), listOf())
        relogio.agora = relogio.agora.plusSeconds(60)
        s.consultar("PAC", "PAC9", listOf(), listOf())
        verify(o, org.mockito.kotlin.times(1)).consultar(eq(sqlMetadados), any(), any())
        assertFalse(sqlUsado(o).contains("ORD_CARREGAMENTO"))

        relogio.agora = relogio.agora.plus(java.time.Duration.ofMinutes(6))
        s.consultar("PAC", "PAC9", listOf(), listOf())
        verify(o, org.mockito.kotlin.times(2)).consultar(eq(sqlMetadados), any(), any())
        assertEquals(sqlNecessidade, sqlUsado(o))
    }

    @Test
    fun `falha ao perguntar ao dicionario sem resposta anterior usa o sql completo e pergunta de novo`() {
        val o = odbcComMetadados(IllegalStateException("odbc fora"), "11")
        val relogio = RelogioManual()
        val s = NecessidadeProducaoService(o, listOf("500.08"), listOf(16), relogio)
        s.consultar("PAC", "PAC9", listOf(), listOf())
        assertEquals(sqlNecessidade, sqlUsado(o))
        s.consultar("PAC", "PAC9", listOf(), listOf())
        verify(o, org.mockito.kotlin.times(1)).consultar(eq(sqlMetadados), any(), any())
        relogio.agora = relogio.agora.plusSeconds(60)
        s.consultar("PAC", "PAC9", listOf(), listOf())
        verify(o, org.mockito.kotlin.times(2)).consultar(eq(sqlMetadados), any(), any())
    }

    @Test
    fun `falha ao perguntar depois de um nao mantem o nao`() {
        val o = odbcComMetadados("00", IllegalStateException("odbc fora"))
        val relogio = RelogioManual()
        val s = NecessidadeProducaoService(o, listOf(), listOf(16), relogio)
        s.consultar("PAC", "PAC9", listOf(), listOf())
        relogio.agora = relogio.agora.plus(java.time.Duration.ofMinutes(6))
        s.consultar("PAC", "PAC9", listOf(), listOf())
        assertFalse(sqlUsado(o).contains("ORD_CARREGAMENTO"))
    }

    @Test
    fun `so a parte do pedido provisionada - nota fica zerada no principal e no detalhe`() {
        val o = odbcComMetadados("10")
        val s = NecessidadeProducaoService(o, listOf("500.08"), listOf(16))
        s.consultar("PAC", "PAC9", listOf(), listOf())
        val sql = sqlUsado(o)
        assertTrue(sql.contains("RDR1 linha") && sql.contains("\"@ORD_CARREGAMENTO\""))
        assertFalse(sql.contains("ORD_CRG_LINHA"))
        assertFalse(sql.contains("ALOCADO_NOTA AS"))
        assertTrue(sql.contains("EM_CARREG_NOTA AS (SELECT CAST(NULL"))

        val detalhe = s.detalhe("PAC1", DetalheNecessidade.EM_CARREGAMENTO, listOf())
        assertEquals(listOf(77), detalhe.documentos.map { it.ordemCarregamento })
        verify(o, org.mockito.kotlin.never()).consultar(eq(sqlEmCarregamentoNota), any(), any())
    }

    @Test
    fun `so a parte da nota provisionada - pedido fica zerado no principal e no detalhe`() {
        val o = odbcComMetadados("01")
        val s = NecessidadeProducaoService(o, listOf("500.08"), listOf(16))
        s.consultar("PAC", "PAC9", listOf(), listOf())
        val sql = sqlUsado(o)
        assertFalse(sql.contains("U_ORD_CARREGAMENTO"))
        assertTrue(sql.contains("EM_CARREG_PEDIDO AS (SELECT CAST(NULL"))
        assertTrue(sql.contains("ORD_CRG_LINHA") && sql.contains("ALOCADO_NOTA AS"))

        val detalhe = s.detalhe("PAC1", DetalheNecessidade.EM_CARREGAMENTO, listOf())
        assertEquals(listOf(78), detalhe.documentos.map { it.ordemCarregamento })
        verify(o, org.mockito.kotlin.never()).consultar(eq(sqlEmCarregamentoPedido), any(), any())
    }

    @Test
    fun `as duas partes provisionadas trazem pedido e nota no detalhe`() {
        val o = odbcComMetadados("11")
        val detalhe = NecessidadeProducaoService(o, listOf("500.08"), listOf(16)).detalhe("PAC1", DetalheNecessidade.EM_CARREGAMENTO, listOf())
        assertEquals(setOf(77, 78), detalhe.documentos.map { it.ordemCarregamento }.toSet())
    }

    @Test
    fun `sondagens concorrentes sao serializadas e a resposta antiga nunca derruba a nova`() {
        val emVoo = java.util.concurrent.atomic.AtomicInteger()
        val maximo = java.util.concurrent.atomic.AtomicInteger()
        val chamadas = java.util.concurrent.atomic.AtomicInteger()
        val primeiraEntrou = java.util.concurrent.CountDownLatch(1)
        val liberar = java.util.concurrent.CountDownLatch(1)
        val o = mock<OdbcClient> {
            on { consultar(any(), any(), any()) } doReturn QueryResponse(rows = listOf())
            on { consultar(eq(sqlDepositos), any(), any()) } doReturn QueryResponse(rows = depositos)
            on { consultar(eq(sqlMetadados), any(), any()) } doAnswer {
                val n = chamadas.incrementAndGet()
                maximo.updateAndGet { m -> maxOf(m, emVoo.incrementAndGet()) }
                try {
                    if (n == 1) { primeiraEntrou.countDown(); liberar.await() }
                    QueryResponse(rows = listOf(if (n == 1) mapOf("Pedido" to "0", "Nota" to "0") else mapOf("Pedido" to "1", "Nota" to "1")))
                } finally { emVoo.decrementAndGet() }
            }
        }
        val relogio = RelogioManual()
        val s = NecessidadeProducaoService(o, listOf("500.08"), listOf(16), relogio)
        val t1 = Thread { s.consultar("PAC", "PAC9", listOf(), listOf()) }
        t1.start()
        primeiraEntrou.await()
        val t2 = Thread { s.consultar("PAC", "PAC9", listOf(), listOf()) }
        t2.start()
        Thread.sleep(200)
        liberar.countDown()
        t1.join(); t2.join()
        assertEquals(1, chamadas.get(), "a segunda chamada espera e reaproveita o 'nao' recem-obtido")
        assertEquals(1, maximo.get())

        relogio.agora = relogio.agora.plus(java.time.Duration.ofMinutes(6))
        s.consultar("PAC", "PAC9", listOf(), listOf())
        relogio.agora = relogio.agora.plus(java.time.Duration.ofDays(3))
        s.consultar("PAC", "PAC9", listOf(), listOf())
        assertEquals(2, chamadas.get(), "o 'sim' completo nao e perguntado nem derrubado depois")
        assertEquals(sqlNecessidade, sqlUsado(o))
    }

    private fun parametrosDe(o: OdbcClient, sql: String): Map<String, Any?> {
        val captor = argumentCaptor<Map<String, Any?>>()
        verify(o).consultar(eq(sql), captor.capture(), any())
        return captor.firstValue
    }

    private fun odbcDeDoisItens(): OdbcClient = mock {
        on { consultar(any(), any(), any()) } doReturn QueryResponse(rows = listOf())
        // PAC-A so tem deposito na filial 2, PAC-B so na 4; a faixa PAC-A..PAC-B enxerga as duas
        on { consultar(eq(sqlDepositos), any(), any()) } doAnswer {
            @Suppress("UNCHECKED_CAST") val p = it.arguments[1] as Map<String, Any?>
            QueryResponse(rows = depositos.filter { d ->
                val filial = d["BPLId"]
                (p["itemDe"] == "PAC-A" && p["itemAte"] == "PAC-A" && filial == "2") ||
                    (p["itemDe"] == "PAC-B" && p["itemAte"] == "PAC-B" && filial == "4") ||
                    (p["itemDe"] == "PAC-A" && p["itemAte"] == "PAC-B" && filial in listOf("2", "4"))
            })
        }
        on { consultar(eq(sqlPedidos), any(), any()) } doReturn QueryResponse(rows = listOf(
            documento("PEDIDO", 1, saldo = "10", contrato = null),
        ))
    }

    @Test
    fun `detalhe com a faixa da consulta usa as filiais da celula e nao so as dos depositos do produto clicado`() {
        val o = odbcDeDoisItens()
        val s = NecessidadeProducaoService(o, listOf("500.08"), listOf(16), RelogioManual())

        val celula = s.consultar("PAC-A", "PAC-B", listOf(), listOf()).filiais
        assertEquals(listOf(2, 4), celula)

        val detalhe = s.detalhe("PAC-A", DetalheNecessidade.PEDIDO, listOf(), listOf(), "PAC-A", "PAC-B")
        assertEquals(celula, parametrosDe(o, sqlPedidos)["filiais"])
        assertEquals(celula, detalhe.filiais)
        assertEquals(BigDecimal("10"), detalhe.total)
    }

    @Test
    fun `detalhe sem faixa mantem o recorte dos depositos elegiveis do produto - filial inelegivel cai ou e recusada`() {
        val o = odbcDeDoisItens()
        val s = NecessidadeProducaoService(o, listOf("500.08"), listOf(16), RelogioManual())

        // PAC-A so tem deposito na filial 2: a 4 e a 0 caem
        s.detalhe("PAC-A", DetalheNecessidade.PEDIDO, listOf(4, 2, 0, 4))
        assertEquals(listOf(2), parametrosDe(o, sqlPedidos)["filiais"])

        val ex = assertThrows<NecessidadeProducaoException> { s.detalhe("PAC-A", DetalheNecessidade.PEDIDO, listOf(4)) }
        assertTrue(ex.message.contains("Nenhuma filial"))
        assertThrows<NecessidadeProducaoException> { s.detalhe("PAC-A", DetalheNecessidade.EM_CARREGAMENTO, listOf(0)) }
    }

    @Test
    fun `faixa incompleta ou produto fora da faixa e 400, e filial fora da faixa continua recusada`() {
        val s = NecessidadeProducaoService(odbcDeDoisItens(), listOf("500.08"), listOf(16), RelogioManual())

        for (par in listOf("PAC-A" to null, null to "PAC-B")) {
            val ex = assertThrows<NecessidadeProducaoException> {
                s.detalhe("PAC-A", DetalheNecessidade.PEDIDO, listOf(), listOf(), par.first, par.second)
            }
            assertTrue(ex.message.contains("faixa"))
        }
        val fora = assertThrows<NecessidadeProducaoException> {
            s.detalhe("PAC-C", DetalheNecessidade.PEDIDO, listOf(), listOf(), "PAC-A", "PAC-B")
        }
        assertTrue(fora.message.contains("fora da faixa"))
        // faixa invertida e normalizada, como na consulta
        s.detalhe("PAC-B", DetalheNecessidade.PEDIDO, listOf(), listOf(), "PAC-B", "PAC-A")

        val filial = assertThrows<NecessidadeProducaoException> {
            s.detalhe("PAC-A", DetalheNecessidade.PEDIDO, listOf(99), listOf(), "PAC-A", "PAC-B")
        }
        assertTrue(filial.message.contains("Nenhuma filial"))
    }

    @Test
    fun `item inelegivel dentro da faixa ao lado de um elegivel e recusado no detalhe`() {
        val o = odbcDeDoisItens()
        val s = NecessidadeProducaoService(o, listOf("500.08"), listOf(16), RelogioManual())

        // PAC-AA esta entre PAC-A e PAC-B, mas nao tem deposito elegivel (o mock nao o devolve na consulta de depositos)
        for (tipo in listOf(DetalheNecessidade.PEDIDO, DetalheNecessidade.EM_CARREGAMENTO, DetalheNecessidade.SEM_PREVISAO)) {
            val ex = assertThrows<NecessidadeProducaoException> { s.detalhe("PAC-AA", tipo, listOf(), listOf(), "PAC-A", "PAC-B") }
            assertTrue(ex.message.contains("Nenhuma filial"))
        }
        verify(o, org.mockito.kotlin.never()).consultar(eq(sqlPedidos), any(), any())

        // o vizinho elegivel segue normal
        s.detalhe("PAC-A", DetalheNecessidade.PEDIDO, listOf(), listOf(), "PAC-A", "PAC-B")
        assertEquals(listOf(2, 4), parametrosDe(o, sqlPedidos)["filiais"])
    }

    @Test
    fun `falha lenta da sondagem e lembrada por um tempo - quem esperava na fila nao repete o timeout`() {
        val chamadas = java.util.concurrent.atomic.AtomicInteger()
        val primeiraEntrou = java.util.concurrent.CountDownLatch(1)
        val liberar = java.util.concurrent.CountDownLatch(1)
        val o = mock<OdbcClient> {
            on { consultar(any(), any(), any()) } doReturn QueryResponse(rows = listOf())
            on { consultar(eq(sqlDepositos), any(), any()) } doReturn QueryResponse(rows = depositos)
            on { consultar(eq(sqlMetadados), any(), any()) } doAnswer {
                chamadas.incrementAndGet()
                primeiraEntrou.countDown()
                liberar.await()
                throw IllegalStateException("timeout")
            }
        }
        val relogio = RelogioManual()
        val s = NecessidadeProducaoService(o, listOf("500.08"), listOf(16), relogio)
        val threads = (1..3).map { Thread { s.consultar("PAC", "PAC9", listOf(), listOf()) } }
        threads[0].start()
        primeiraEntrou.await()
        threads.drop(1).forEach { it.start() }
        Thread.sleep(200)
        liberar.countDown()
        threads.forEach { it.join() }
        assertEquals(1, chamadas.get())
        assertEquals(sqlNecessidade, sqlUsado(o))

        relogio.agora = relogio.agora.plusSeconds(30)
        s.consultar("PAC", "PAC9", listOf(), listOf())
        assertEquals(1, chamadas.get(), "dentro do backoff")
        relogio.agora = relogio.agora.plusSeconds(30)
        liberar.countDown()
        s.consultar("PAC", "PAC9", listOf(), listOf())
        assertEquals(2, chamadas.get(), "passado o backoff pergunta de novo")
    }

    @Test
    fun `a consulta de metadados lista toda tabela e campo que o sql de carregamento usa`() {
        val trecho = sqlNecessidade.substringAfter("EM_CARREG_PEDIDO AS (").substringBefore("\nSELECT\n    item.") +
            sqlEmCarregamentoPedido + sqlEmCarregamentoNota
        val campos = Regex("\\bU_([A-Za-z_]+)\\b").findAll(trecho).map { it.groupValues[1] }.toSet()
        assertTrue(campos.containsAll(setOf("ORD_CARREGAMENTO", "Status", "baseType", "docEntryFatura", "baseLine", "qtdRetirada")), campos.toString())
        // U_venda_futura e do cabecalho do pedido/nota, ja usado pelas colunas Pedido e Sem previsao: nao e do carregamento
        for (campo in campos - "venda_futura") assertTrue(sqlMetadados.contains("'$campo'"), "metadados nao confere o campo U_$campo")
        for (tabela in listOf("ORD_CARREGAMENTO", "ORD_CRG_LINHA")) assertTrue(sqlMetadados.contains("'$tabela'"))
        assertFalse(sqlMetadados.contains(":"), "sem binds")
    }

}

class NecessidadeProducaoJsonTest {
    @Test
    fun `json da linha traz as colunas novas e nao tem a fabricar`() {
        val json = JacksonMappers.kotlin().writeValueAsString(
            br.andrew.sap.model.logistica.NecessidadeProducaoLinha(
                "PAC1", "P", null, null, null, null, null, BigDecimal("10"), BigDecimal("15"), BigDecimal("1"),
                BigDecimal("2"), BigDecimal("3"), BigDecimal("4"),
            )
        )
        assertTrue(json.contains("\"semPrevisao\":2"), json)
        assertTrue(json.contains("\"emProducao\":3"), json)
        assertTrue(json.contains("\"emCarregamento\":4"), json)
        assertTrue(!json.contains("aFabricar", ignoreCase = true) && !json.contains("saldoParaPedido") && !json.contains("simplesFaturamento"), json)
    }
}
