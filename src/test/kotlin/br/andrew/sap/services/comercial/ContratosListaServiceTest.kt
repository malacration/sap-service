package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.OdbcException
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.core.io.DefaultResourceLoader
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** Quem ve quais contratos: o recorte vai em toda consulta, sai so do login e nem filtro nem link da pagina seguinte o mudam. */
class ContratosListaServiceTest {
    private class Consulta(val sql: String, val params: Map<String, Any?>, val maxRows: Int, val segundos: Int)

    private val consultas = mutableListOf<Consulta>()
    private var linhas = listOf<Map<String, Any?>>()
    private var ids = listOf<Int>()
    private var atraso = 0L
    private val odbc = mock<OdbcClient>().also {
        whenever(it.consultarAte(any(), any(), any(), any())).thenAnswer { c ->
            Thread.sleep(atraso)
            val sql = c.getArgument<String>(1)
            consultas += Consulta(sql, c.getArgument(2), c.getArgument(3), c.getArgument(0))
            QueryResponse(rows = when {
                "\"Total\"" in sql -> linhas
                "SELECT DISTINCT" in sql -> listOf(mapOf("Codigo" to 5, "Nome" to "Vendedor 5"))
                else -> ids.map { id -> mapOf("DocEntry" to id) }
            })
        }
    }
    private val pernas = mock<PernasSoltasContratoService>().also { whenever(it.problemas(any(), any())).thenReturn(emptyMap()) }
    private val service = ContratosListaService(odbc, pernas, "APROP")

    private fun usuario(vararg papeis: String, id: String = "60", origem: UserOriginEnum = UserOriginEnum.SalePerson, filiais: List<Int> = listOf(2)) =
        User(id, "Fulano", origem, "fulano", "", "", filiais, papeis.toList())

    private fun linha(id: Int, total: Int = 1, condicao: Int? = 76, data: String = "2026-12-10T00:00") = mapOf<String, Any?>("DocEntry" to id,
        "DocNum" to id, "Series" to 1, "U_orderDocEntry" to 9, "U_cardCode" to "C1", "U_cardName" to "Cliente", "U_vendedor" to 60, "U_filial" to 2,
        "U_valorFrete" to "0", "U_valorProdutos" to "100.5", "U_condicaoPagamento" to condicao, "U_status" to "aberto", "U_dataCriacao" to data,
        "Entregue" to "40.25", "AEntregar" to "60.25", "Desbalanceado" to 1, "Vencido" to 0, "Total" to total)

    /** O recorte mandado, conferido em todas as consultas que a chamada fez: (todos, vendedor, filiais). */
    private fun recorte(chamada: () -> Unit): Triple<Any?, Any?, Any?> {
        consultas.clear()
        chamada()
        val recortes = consultas.map { Triple(it.params["todos"], it.params["vendedor"], it.params["filiais"]) }.toSet()
        return recortes.single()
    }

    /** Pagina, pagina seguinte e as duas consultas do filtro de problemas, cada uma com todos os filtros ligados. */
    private fun emTudo(u: User): Triple<Any?, Any?, Any?> {
        ids = listOf(1); linhas = (1..21).map { linha(it, 30) }
        whenever(pernas.problemas(any(), any())).thenReturn(mapOf(1 to listOf("x")))
        val filtros = FiltrosContratos(null, vendedor = 99, situacoes = FiltroContrato.entries.toSet())
        val link = service.primeiraPagina(usuario("admin"), filtros).nextLink
        val recortes = listOf(recorte { service.primeiraPagina(u, FiltrosContratos()) }, recorte { service.primeiraPagina(u, filtros) },
            recorte { service.proximaPagina(u, link) })
        return recortes.toSet().single()
    }

    private fun ve(todos: Int, vendedor: Int, vararg filiais: Int) = Triple<Any?, Any?, Any?>(todos, vendedor, filiais.toList().ifEmpty { listOf(-2) })

    private val valores = mapOf<String, Any?>("TotalContrato" to "120.504", "Diferenca" to "20.504", "Adiantamentos" to "100", "Recebido" to "30",
        "FreteAEntregar" to "5", "U_valorFrete" to "20", "Entregue" to "40.25", "AEntregar" to "75.25")

    private fun resumo(vararg mudar: Pair<String, Any?>): ResumoContrato {
        linhas = listOf(linha(7) + valores + mudar)
        return service.resumo(7)!!
    }

    @Test fun `resumo le o contrato pela consulta da lista, sem recorte, em qualquer status e com nenhum filtro ligado`() {
        resumo()
        val c = consultas.single()
        assertEquals(mapOf("todos" to 1, "idContrato" to 7, "status" to listOf("todos"), "filial" to -1, "cliente" to "-1", "vendedorFiltro" to -2,
            "soProblemas" to 0, "soDesbalanceados" to 0, "soPendentes" to 0, "soVencidos" to 0, "aposContrato" to 0), c.params.filterKeys {
            it !in setOf("vendedor", "filiais", "hoje", "apropriacao", "problemas", "aposData") })
        linhas = emptyList()
        assertNull(service.resumo(7))
        // -1 na consulta e "sem filtro": traria o contrato de outro
        assertThrows<IllegalArgumentException> { service.resumo(-1) }
        assertThrows<IllegalStateException> { linhas = listOf(linha(8) + valores); service.resumo(7) }
    }

    @Test fun `resumo diz se falta ou sobra adiantamento pelo sinal e pela regra da lista`() {
        fun de(vararg mudar: Pair<String, Any?>) = resumo(*mudar).let { it.situacao to it.diferenca?.toPlainString() }
        assertEquals(SituacaoResumo.FALTAM to "20.50", de())
        assertEquals(SituacaoResumo.SOBRAM to "20.50", de("Diferenca" to "-20.504"))
        assertEquals(SituacaoResumo.BALANCEADO to "0.00", de("Diferenca" to "0.10", "Desbalanceado" to 0))
        assertEquals(SituacaoResumo.CANCELADO to null, de("U_status" to "cancelado", "Desbalanceado" to 0, "AEntregar" to null, "FreteAEntregar" to null))
    }

    @Test fun `resumo separa o frete a entregar e explica a conta que nao fecha`() {
        resumo().let {
            assertEquals(listOf("120.50", "20.00", "40.25", "75.25", "5.00", "100.00", "30.00"),
                listOf(it.total, it.frete, it.entregue, it.aEntregar, it.freteAEntregar, it.adiantamentos, it.recebido).map { v -> v?.toPlainString() })
            // 120,504 - 40,25 - 75,25 - 5 = 0,004: dentro da folga
            assertEquals(listOf("0.00", "0.00"), listOf(it.diferencaDasNotas, it.entregueSemCobertura).map { v -> v?.toPlainString() })
        }
        assertEquals("30.25", resumo("Entregue" to "10").diferencaDasNotas?.toPlainString())
        assertEquals("-9.75", resumo("Entregue" to "50").diferencaDasNotas?.toPlainString())
        assertEquals("0.00", resumo("Entregue" to "100.10").entregueSemCobertura?.toPlainString())
        assertEquals("0.11", resumo("Entregue" to "100.11").entregueSemCobertura?.toPlainString())
        resumo("U_status" to "cancelado", "Desbalanceado" to 0, "AEntregar" to null, "FreteAEntregar" to null, "Entregue" to "500").let {
            assertEquals(listOf(null, null, null, null), listOf(it.aEntregar, it.freteAEntregar, it.diferencaDasNotas, it.entregueSemCobertura))
        }
    }

    @Test fun `valor que nao veio e erro, nunca zero`() {
        listOf("TotalContrato", "Diferenca", "Adiantamentos", "Recebido", "Entregue").forEach { campo ->
            assertThrows<IllegalArgumentException>(campo) { resumo(campo to null) }
        }
    }

    @Test fun `admin ve todas e o vendedor so os proprios, sem filial`() {
        listOf(arrayOf("admin"), arrayOf("admin", "vendedor_admin")).forEach {
            assertEquals(1, emTudo(usuario(*it, id = "99", origem = UserOriginEnum.EmployeesInfo, filiais = listOf(4))).first)
        }
        assertEquals(ve(0, 60), emTudo(usuario("vendedor")))
    }

    @Test fun `vendedor_admin ve as filiais dele e os proprios contratos, sem limite de 20 filiais`() {
        assertEquals(ve(0, 60, 4, 11), emTudo(usuario("vendedor_admin", "vendedor", filiais = listOf(11, 4, 11))))
        assertEquals(ve(0, 60, *(1..45).toList().toIntArray()), emTudo(usuario("vendedor_admin", filiais = (45 downTo 1).toList())))
        assertEquals(ve(0, 60), emTudo(usuario("vendedor_admin", filiais = emptyList())))
        // colaborador 60: o vendedor 60 e outra pessoa
        val colaborador = usuario("vendedor_admin", origem = UserOriginEnum.EmployeesInfo, filiais = listOf(4))
        assertEquals(ve(0, -2, 4), emTudo(colaborador))
        assertEquals(ve(0, 7, 4), emTudo(colaborador.also { it.salesPersonCode = 7 }))
    }

    @Test fun `papeis da venda futura sozinhos veem so as proprias filiais`() {
        listOf("vf_adiantamento", "vf_devolucao_entrega", "vendedor_viewer").forEach { papel ->
            fun quem(filiais: List<Int>, origem: UserOriginEnum = UserOriginEnum.EmployeesInfo) = usuario(papel, origem = origem, filiais = filiais)
            assertEquals(ve(0, -2, 4, 11), emTudo(quem(listOf(4, 11))), papel)
            assertEquals(ve(0, -2, 4), emTudo(quem(listOf(4)).also { it.salesPersonCode = 7 }), papel)
            // o login interno de vendedor traz as filiais do vendedor: o vendedor_viewer nao le por elas
            assertEquals(if (papel == "vendedor_viewer") ve(0, -2) else ve(0, -2, 4), emTudo(quem(listOf(4), UserOriginEnum.SalePerson)), papel)
            assertEquals(ve(0, -2), emTudo(quem(emptyList())), papel)
        }
    }

    @Test fun `vendedor sem vinculo e cobranca nao ganham carteira, e o viewer so ganha com o papel vendedor`() {
        fun quem(vararg papeis: String) = usuario(*papeis, origem = UserOriginEnum.EmployeesInfo, filiais = listOf(4))
        assertEquals(ve(0, -2), emTudo(quem("vendedor")))
        assertEquals(ve(0, -2), emTudo(quem("cobranca")))
        assertEquals(ve(0, -2, 4), emTudo(quem("cobranca", "vf_adiantamento")))
        val u = usuario("vendedor_viewer").also { it.filiaisColaborador = listOf(4); it.salesPersonCode = 7 }
        assertEquals(ve(0, -2, 4), emTudo(u))
        u.roles += "vendedor"
        assertEquals(ve(0, 7, 4), emTudo(u))
    }

    @Test fun `os filtros vao por parametro e o vendedor filtrado nao troca a carteira`() {
        service.primeiraPagina(usuario("vendedor"), FiltrosContratos(setOf(Status.entregue, Status.aberto), filial = 4, cliente = "x' OR 1=1", vendedor = -1,
            situacoes = setOf(FiltroContrato.tituloVencido)))
        val c = consultas.single()
        assertFalse("x' OR" in c.sql)
        assertEquals(mapOf("todos" to 0, "vendedor" to 60, "filiais" to listOf(-2), "status" to listOf("aberto", "entregue"), "filial" to 4, "idContrato" to -1,
            "cliente" to "x' OR 1=1", "vendedorFiltro" to -1, "soVencidos" to 1, "soPendentes" to 0, "soDesbalanceados" to 0, "soProblemas" to 0,
            "problemas" to listOf(-2), "hoje" to CarimboPortal.hoje().toString(), "apropriacao" to "APROP", "aposContrato" to 0,
            "aposData" to "1900-01-01"), c.params)
    }

    @Test fun `cada consulta manda exatamente os parametros que o SQL usa`() {
        emTudo(usuario("admin")); service.vendedores(usuario("admin"))
        assertEquals(3, consultas.map { it.sql }.toSet().size)
        consultas.forEach { assertEquals(Regex("(?<!:):([A-Za-z]\\w*)").findAll(it.sql).map { m -> m.groupValues[1] }.toSet(), it.params.keys) }
    }

    @Test fun `numero do contrato ignora o status, mas nao o recorte`() {
        service.primeiraPagina(usuario("vendedor"), FiltrosContratos(setOf(Status.aberto), idContrato = 658))
        consultas.single().params.let { assertEquals(listOf("todos"), it["status"]); assertEquals(658, it["idContrato"]); assertEquals(60, it["vendedor"]) }
    }

    @Test fun `a linha leva valores, sinais e problemas, e o a vista tem nome`() {
        linhas = listOf(linha(7, 2, condicao = -1), linha(5, 2))
        whenever(pernas.problemas(listOf(7, 5), 2)).thenReturn(mapOf(5 to listOf("NF 1 solta")))
        val p = service.primeiraPagina(usuario("admin"), FiltrosContratos())
        assertEquals(2, p.total); assertEquals("", p.nextLink)
        val (a, b) = p.content
        assertEquals("À vista", a.nomeCondicao); assertNull(b.nomeCondicao)
        assertEquals(listOf<String>(), a.problemas); assertEquals(listOf("NF 1 solta"), b.problemas)
        assertEquals("40.25", a.entregue.toString()); assertEquals("60.25", a.aEntregar.toString()); assertEquals("100.5", a.valorProdutos.toString())
        assertTrue(a.desbalanceado); assertFalse(a.tituloVencido); assertEquals("2026-12-10", a.criado)
    }

    @Test fun `cancelado sai com A entregar nulo, e nao zero`() {
        linhas = listOf(linha(7) + mapOf("U_status" to "cancelado", "AEntregar" to null))
        service.primeiraPagina(usuario("admin"), FiltrosContratos(null)).content.single().let {
            assertNull(it.aEntregar); assertEquals("40.25", it.entregue.toString())
        }
    }

    @Test fun `a pagina seguinte continua da ultima linha mostrada, com os mesmos filtros`() {
        linhas = (40 downTo 20).map { linha(it, 33) }
        val filtros = FiltrosContratos(null, filial = 4, cliente = "C&1=2", vendedor = 5, situacoes = setOf(FiltroContrato.entregaPendente, FiltroContrato.desbalanceado))
        val p = service.primeiraPagina(usuario("admin"), filtros)
        assertEquals((40 downTo 21).toList(), p.content.map { it.docEntry }); assertEquals(33, p.total)
        val primeira = consultas.single().params
        consultas.clear()
        service.proximaPagina(usuario("admin"), p.nextLink)
        assertEquals(primeira + mapOf("aposContrato" to 21, "aposData" to "2026-12-10"), consultas.single().params)
    }

    @Test fun `varios status seguem para a pagina seguinte, e o recorte de cada papel e o mesmo com um, dois ou todos`() {
        linhas = (40 downTo 20).map { linha(it, 33) }
        val pedidos = mapOf(setOf(Status.aberto) to listOf("aberto"), setOf(Status.cancelado, Status.aberto) to listOf("aberto", "cancelado"),
            Status.entries.toSet() to listOf("aberto", "entregue", "concluido", "cancelado"), null to listOf("todos"))
        listOf("admin", "vendedor", "vendedor_admin", "vendedor_viewer", "vf_adiantamento", "vf_devolucao_entrega", "cobranca").forEach { papel ->
            val u = usuario(papel, origem = UserOriginEnum.EmployeesInfo, filiais = listOf(4))
            val recortes = pedidos.map { (status, esperado) ->
                recorte {
                    service.proximaPagina(u, service.primeiraPagina(u, FiltrosContratos(status)).nextLink)
                    assertEquals(listOf(esperado, esperado), consultas.map { it.params["status"] }, papel)
                }
            }
            assertEquals(1, recortes.toSet().size, papel)
        }
    }

    @Test fun `com o filtro de problemas procura em todos os visiveis e sem nenhum nem consulta a pagina`() {
        ids = listOf(3, 2, 1)
        val filtro = FiltrosContratos(situacoes = setOf(FiltroContrato.problema))
        assertEquals(PaginaContratos(emptyList(), "", 0), service.primeiraPagina(usuario("admin"), filtro))
        assertEquals(1, consultas.size)
        whenever(pernas.problemas(listOf(3, 2, 1), 10)).thenReturn(mapOf(2 to listOf("NF 1 solta")))
        linhas = listOf(linha(2))
        assertEquals(listOf("NF 1 solta"), service.primeiraPagina(usuario("admin"), filtro).content.single().problemas)
        consultas.last().params.let { assertEquals(1, it["soProblemas"]); assertEquals(listOf(2), it["problemas"]) }
        verify(pernas, never()).problemas(eq(listOf(2)), any())
    }

    @Test fun `pernas soltas fora do ar - a pagina abre dizendo que nao conferiu, e o filtro falha em vez de vir vazio`() {
        linhas = listOf(linha(2)); ids = listOf(2)
        whenever(pernas.problemas(any(), any())).thenThrow(OdbcException("timeout", "x"))
        assertNull(service.primeiraPagina(usuario("admin"), FiltrosContratos()).content.single().problemas)
        assertThrows<OdbcException> { service.primeiraPagina(usuario("admin"), FiltrosContratos(situacoes = setOf(FiltroContrato.problema))) }
    }

    private fun <T> cronometrar(bloco: () -> T): Pair<T, Long> {
        val inicio = System.nanoTime()
        return bloco() to Duration.ofNanos(System.nanoTime() - inicio).toMillis()
    }

    /** Com os prazos de verdade: a conferencia presa nao pode virar "em andamento" nem passar do corte de 1,6 s do proxy. */
    @Test @Timeout(20) fun `conferencia presa - a pagina abre no primeiro pedido, dentro do corte do proxy`() {
        linhas = listOf(linha(2))
        val presa = CountDownLatch(1)
        whenever(pernas.problemas(any(), any())).thenAnswer { presa.await(); emptyMap<Int, List<String>>() }
        val admin = usuario("admin")
        val (pagina, ms) = cronometrar { LeiturasContratoNoPrazo(travaLocal()).lista(admin, listOf("aberto")) { service.primeiraPagina(admin, FiltrosContratos()) } }
        presa.countDown()
        assertNull(pagina.content.single().problemas); assertEquals(1, pagina.total)
        assertTrue(ms < 1500, "levou $ms ms")
    }

    @Test @Timeout(20) fun `pagina que ja passou do prazo ainda confere os problemas, porque a tela vai repetir o pedido`() {
        linhas = listOf(linha(2)); atraso = 150
        service.prazoProblemas = Duration.ofMillis(100)
        whenever(pernas.problemas(any(), any())).thenReturn(mapOf(2 to listOf("NF 1 solta")))
        assertEquals(listOf("NF 1 solta"), service.primeiraPagina(usuario("admin"), FiltrosContratos()).content.single().problemas)
    }

    @Test @Timeout(20) fun `com o filtro de problemas a conferencia demorada e esperada, e nao vira lista sem aviso`() {
        linhas = listOf(linha(2)); ids = listOf(2)
        service.prazoProblemas = Duration.ofMillis(50)
        whenever(pernas.problemas(any(), any())).thenAnswer { Thread.sleep(200); mapOf(2 to listOf("NF 1 solta")) }
        val p = service.primeiraPagina(usuario("admin"), FiltrosContratos(situacoes = setOf(FiltroContrato.problema)))
        assertEquals(listOf("NF 1 solta"), p.content.single().problemas)
    }

    @Test fun `toda consulta da lista tem limite curto no sap-odbc`() {
        emTudo(usuario("admin")); service.vendedores(usuario("admin"))
        assertEquals(setOf(10), consultas.map { it.segundos }.toSet())
        verify(pernas, atLeastOnce()).problemas(any(), eq(2))
    }

    @Test fun `falha da consulta sobe - nunca vira lista vazia`() {
        val fora = mock<OdbcClient>().also { whenever(it.consultarAte(any(), any(), any(), any())).thenThrow(OdbcException("resultado_truncado", "x")) }
        val s = ContratosListaService(fora, pernas, "APROP")
        assertThrows<OdbcException> { s.primeiraPagina(usuario("admin"), FiltrosContratos()) }
        assertThrows<OdbcException> { s.vendedores(usuario("admin")) }
        assertThrows<IllegalStateException> { ContratosListaService(odbc, pernas, " ").primeiraPagina(usuario("admin"), FiltrosContratos()) }
    }

    @Test fun `opcoes de vendedor so para quem ve mais que a carteira, e com o recorte`() {
        assertEquals(listOf<VendedorDaLista>(), service.vendedores(usuario("vendedor")))
        verifyNoInteractions(odbc)
        assertEquals(listOf(VendedorDaLista(5, "Vendedor 5")), service.vendedores(usuario("vendedor_admin")))
        consultas.single().params.let { assertEquals(listOf(2), it["filiais"]); assertEquals(0, it["todos"]); assertEquals(listOf("todos"), it["status"]) }
    }

    @Test fun `link de outra consulta, com campo a mais, repetido ou invalido e recusado sem consultar`() {
        val bom = "contratos?status=aberto&idContrato=-1&filial=-1&cliente=-1&vendedor=&filtros=&apos=2026-12-10_21"
        service.proximaPagina(usuario("vendedor"), bom)
        consultas.clear()
        listOf("", "x", "%zz", "../v2/Users", "SQLQueries('contratos-vendafutura-v2.sql')/List?status='aberto'&\$skip=20", "$bom&todos=1", "$bom&vendedor=1",
            bom.replace("filial=-1&", ""), bom.replace("status=aberto", "status=outro"),
            bom.replace("status=aberto", "status=aberto%2Coutro"), bom.replace("status=aberto", "status=todos%2Caberto"), bom.replace("status=aberto", "status="), bom.replace("filtros=", "filtros=outro"),
            bom.replace("vendedor=", "vendedor=x"), bom.replace("_21", "_0"), bom.replace("_21", ""), bom.replace("2026-12-10", "ontem"),
            bom.replace("cliente=-1", "cliente=%zz")).forEach {
            assertThrows<PedidoRecusadoException>(it) { service.proximaPagina(usuario("vendedor"), it) }
        }
        assertTrue(consultas.isEmpty())
    }

    @Test fun `quem lista contratos carrega a pagina seguinte e as opcoes do filtro`() {
        val regras = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
        fun pode(papel: String) = listOf(regras.isAuthorized("/contrato-venda-futura/nextlink", "post", usuario(papel)),
            regras.isAuthorized("/contrato-venda-futura/vendedores", "get", usuario(papel))).toSet().single()
        listOf("vendedor", "vendedor_admin", "vendedor_viewer", "vf_adiantamento", "vf_devolucao_entrega").forEach { assertTrue(pode(it), it) }
        listOf("sem_papel", "cobranca").forEach { assertFalse(pode(it), it) }
    }
}
