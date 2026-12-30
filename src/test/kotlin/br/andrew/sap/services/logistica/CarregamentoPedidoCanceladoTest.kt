package br.andrew.sap.services.logistica

import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.Product
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource

class CarregamentoPedidoCanceladoTest {

    //Consultas da ordem de carregamento: as de leitura da ordem moraram em views/ (SQLQueries) e hoje estao em odbc/ (sap-odbc).
    private fun view(nome: String) =
        if (ClassPathResource("odbc/$nome").exists()) br.andrew.sap.services.odbc.SqlResource.carregar("odbc/$nome")
        else ClassPathResource("views/carregamento/$nome").inputStream.bufferedReader().readText()

    private fun pedido(cancelado: Cancelled?) = OrderSales("C1", "2026-12-01", listOf(Product("ITEM1", "10", "1").also { it.DocEntry = 1; it.LineNum = 0; it.U_ORD_CARREGAMENTO = 5 })).also {
        it.DocEntry = "1"
        it.Cancelled = cancelado
    }

    @Test
    fun `pedido cancelado nao gera PATCH de liberacao`() {
        assertNull(CarregamentoService.liberacaoDoPedido(pedido(Cancelled.tYES), 5, emptySet()))
    }

    @Test
    fun `pedido nao cancelado limpa a ordem em todas as linhas`() {
        val upd = CarregamentoService.liberacaoDoPedido(pedido(Cancelled.tNO), 5, emptySet())!!
        assertEquals(1, upd.DocumentLines.size)
        assertNull(upd.DocumentLines[0].U_ORD_CARREGAMENTO)
    }

    @Test
    fun `pedido cancelado nao e vinculado a ordem`() {
        assertNull(CarregamentoService.vinculoDoPedido(pedido(Cancelled.tYES), "44", emptySet()))
        assertEquals("44", CarregamentoService.vinculoDoPedido(pedido(Cancelled.tNO), "44", emptySet())!!.DocumentLines[0].U_ORD_CARREGAMENTO)
    }

    @Test
    fun `pedido fechado nao e vinculado nem liberado, aberto sim`() {
        fun p(st: DocumentStatus) = pedido(Cancelled.tNO).also { it.DocumentStatus = st }
        assertNull(CarregamentoService.vinculoDoPedido(p(DocumentStatus.bost_Close), "44", emptySet()))
        assertNull(CarregamentoService.liberacaoDoPedido(p(DocumentStatus.bost_Close), 5, emptySet()))
        assertNotNull(CarregamentoService.vinculoDoPedido(p(DocumentStatus.bost_Open), "44", emptySet()))
        assertNull(CarregamentoService.vinculoDoPedido(pedido(Cancelled.tYES).also { it.DocumentStatus = DocumentStatus.bost_Open }, "44", emptySet()))
    }

    @Test
    fun `PATCH leva so linhas abertas e pedido sem linha aberta nao gera PATCH`() {
        fun linha(n: Int, st: String) = Product("ITEM$n", "10", "1").also { it.DocEntry = 1; it.LineNum = n; it.LineStatus = st; it.U_ORD_CARREGAMENTO = 5 }
        fun p(vararg l: DocumentLines) = OrderSales("C1", "2026-12-01", l.toList()).also { it.DocEntry = "1"; it.Cancelled = Cancelled.tNO; it.DocumentStatus = DocumentStatus.bost_Open }
        val misto = p(linha(0, "bost_Close"), linha(1, "bost_Open"), linha(2, "bost_Open"))
        listOf(CarregamentoService.vinculoDoPedido(misto, "44", emptySet()), CarregamentoService.liberacaoDoPedido(misto, 5, emptySet())).forEach {
            assertEquals(listOf(1, 2), it!!.DocumentLines.map { l -> l.LineNum })
        }
        assertNull(CarregamentoService.vinculoDoPedido(p(linha(0, "bost_Close"), linha(1, "bost_Close")), "44", emptySet()))
        assertNull(CarregamentoService.liberacaoDoPedido(p(linha(0, "bost_Close")), 5, emptySet()))
    }

    @Test
    fun `nota gerada da ordem nao leva linha fechada do pedido`() {
        fun linha(n: Int, st: String, ordem: Int) = Product("ITEM$n", "10", "1").also { it.DocEntry = 1; it.LineNum = n; it.LineStatus = st; it.U_ORD_CARREGAMENTO = ordem }
        val pedido = OrderSales("C1", "2026-12-01", listOf(linha(0, "bost_Close", 7), linha(1, "bost_Open", 7), linha(2, "bost_Open", 8)))
        val linhas = CarregamentoService.linhasParaFaturar(pedido, 7)
        assertEquals(listOf(1), linhas.map { it.LineNum })
        val payload = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()
            .writeValueAsString(OrderSales("C1", "2026-12-01", linhas, "1").also { it.docObjectCode = br.andrew.sap.model.sap.documents.DocumentTypes.oOrders }.toDocument(br.andrew.sap.model.sap.documents.DocumentTypes.oInvoices, 1))
        assertTrue(payload.contains("ITEM1"))
        assertFalse(payload.contains("ITEM0") || payload.contains("ITEM2"), payload)
    }

    private fun linhaSql(pedido: Int, n: Int, qtd: Double, st: String = "O") = LinhaPedido(pedido, n, qtd, 1000 + pedido, st)
    private fun doc(tipo: Int, doc: Int, pedido: Int, n: Int, qtd: Double, ordem: Int) = NotaPedido(doc, pedido, n, qtd, ordem, tipo)

    @Test
    fun `fluxo gerar - 400 - importar - repetir (A faturado no SAP e B pendente)`() {
        val linhas = listOf(linhaSql(1, 0, 5.0, "C"), linhaSql(2, 0, 3.0))
        val naoLigada = listOf(doc(13, 500, 1, 0, 5.0, 0))
        val antes = CarregamentoService.planoDeGeracao(7, linhas, naoLigada)
        assertEquals("Pedido(s) 1001 já têm nota ou entrega no SAP. Use \"Importar notas e entregas do SAP\" antes de gerar.", antes.recusa())
        val depois = CarregamentoService.planoDeGeracao(7, linhas, listOf(doc(13, 500, 1, 0, 5.0, 7)))
        assertNull(depois.recusa())
        assertEquals(setOf(2 to 0), depois.aGerar)
        val aberto = OrderSales("C1", "2026-12-01", listOf(Product("I", "3", "1").also { it.DocEntry = 2; it.LineNum = 0; it.U_ORD_CARREGAMENTO = 7 })).also {
            it.DocEntry = "2"; it.DocumentStatus = DocumentStatus.bost_Open
        }
        val ja = OrderSales("C1", "2026-12-01", listOf(Product("J", "5", "1").also { it.DocEntry = 1; it.LineNum = 0; it.U_ORD_CARREGAMENTO = 7; it.LineStatus = "bost_Close" })).also {
            it.DocEntry = "1"; it.DocumentStatus = DocumentStatus.bost_Close
        }
        assertEquals(listOf("2"), CarregamentoService.pedidosParaFaturar(listOf(ja, aberto), 7, depois.aGerar).map { it.first.DocEntry })
        assertTrue(CarregamentoService.planoDeGeracao(7, linhas, listOf(doc(13, 500, 1, 0, 5.0, 7), doc(13, 501, 2, 0, 3.0, 7))).aGerar.isEmpty())
    }

    @Test
    fun `pedido misto (uma linha aberta e uma fechada faturada no SAP) recusa ate importar`() {
        val linhas = listOf(linhaSql(1, 0, 5.0), linhaSql(1, 1, 2.0, "C"))
        val solta = listOf(doc(13, 500, 1, 1, 2.0, 0))
        assertEquals(listOf("1001"), CarregamentoService.planoDeGeracao(7, linhas, solta).importar)
        assertNotNull(CarregamentoService.planoDeGeracao(7, linhas, solta).recusa())
        val importada = CarregamentoService.planoDeGeracao(7, linhas, listOf(doc(13, 500, 1, 1, 2.0, 7)))
        assertNull(importada.recusa())
        assertEquals(setOf(1 to 0), importada.aGerar)
    }

    @Test
    fun `linha fechada coberta so por nota de outra ordem, ou so parcial, nao se gera`() {
        assertEquals(listOf("1001"), CarregamentoService.planoDeGeracao(7, listOf(linhaSql(1, 0, 5.0, "C")), listOf(doc(13, 500, 1, 0, 5.0, 99))).bloqueados)
        assertEquals(listOf("1001"), CarregamentoService.planoDeGeracao(7, listOf(linhaSql(1, 0, 5.0)), listOf(doc(13, 500, 1, 0, 2.0, 7))).bloqueados)
    }

    @Test
    fun `entrega feita direto do pedido e ligada na importacao e a cobertura passa`() {
        val linhas = listOf(linhaSql(1, 0, 5.0, "C"))
        val entrega = doc(15, 900, 1, 0, 5.0, 0)
        assertEquals(listOf(1), CarregamentoService.pedidosSemNota(7, linhas, listOf(entrega), somenteVinculadas = true))
        val gravadas = mutableListOf<Int>()
        val r = CarregamentoService.vincularNotas(7, linhas, listOf(entrega), 0, { LeituraNota(0, "e") }) { n, _ -> gravadas += n; true }
        assertEquals(listOf(900), gravadas)
        assertEquals(listOf(900), r.vinculadas)
        assertTrue(r.todosFaturados)
        val ligada = doc(15, 900, 1, 0, 5.0, 7)
        assertTrue(CarregamentoService.pedidosSemNota(7, linhas, listOf(ligada), somenteVinculadas = true).isEmpty())
        assertNull(CarregamentoService.planoDeGeracao(7, linhas, listOf(ligada)).recusa())
        assertTrue(CarregamentoService.planoDeGeracao(7, linhas, listOf(ligada)).aGerar.isEmpty())
    }

    @Test
    fun `views de importacao - entrega de pedido casa por DLN1 BaseType 17 e traz Tipo`() {
        val e = sql("entregas-pedidos-ordem.sql")
        assertTrue(e.contains("l.\"BaseType\" = 17"))
        assertTrue(e.contains("15 AS \"Tipo\""))
        assertTrue(e.contains("i.\"CANCELED\" = 'N'"))
        assertTrue(sql("notas-pedidos-ordem.sql").contains("13 AS \"Tipo\""))
        assertFalse(listOf(e, sql("linhas-pedidos-ordem.sql")).any { it.contains("--") || it.contains("/*") })
    }

    @Test
    fun `plano expoe as linhas a gerar com item e quantidade inteira, e recusa vira mensagem`() {
        val linhas = listOf(LinhaPedido(2, 1, 3.0, 1002, "O", "ITEM-B"), LinhaPedido(2, 0, 4.0, 1002, "O", "ITEM-A"), linhaSql(1, 0, 5.0, "C"))
        val plano = CarregamentoService.planoDeGeracao(7, linhas, listOf(doc(13, 500, 1, 0, 5.0, 7)))
        assertNull(plano.recusa())
        assertEquals(listOf(Triple(2, 0, "ITEM-A"), Triple(2, 1, "ITEM-B")), plano.linhasAGerar.map { Triple(it.DocEntry, it.LineNum, it.ItemCode) })
        assertEquals(listOf(4.0, 3.0), plano.linhasAGerar.map { it.Quantity })
        assertEquals(1002, plano.linhasAGerar.first().DocNum)
        assertNotNull(CarregamentoService.planoDeGeracao(7, listOf(linhaSql(1, 0, 5.0, "C")), listOf(doc(13, 500, 1, 0, 5.0, 0))).recusa())
    }

    @Test
    fun `plano e lote precisam bater, senao a ordem mudou`() {
        fun linha(de: Int, n: Int) = Product("I", "1", "1").also { it.DocEntry = de; it.LineNum = n }
        val pedido = OrderSales("C1", "2026-12-01", listOf(linha(2, 0))).also { it.DocEntry = "2" }
        val lote = listOf(pedido to listOf<br.andrew.sap.model.sap.documents.base.DocumentLines>(linha(2, 0)))
        assertTrue(CarregamentoService.linhasForaDoLote(setOf(2 to 0), lote).isEmpty())
        assertEquals(setOf(2 to 1), CarregamentoService.linhasForaDoLote(setOf(2 to 0, 2 to 1), lote))
        assertEquals("A ordem mudou no SAP durante a geração, recarregue e tente de novo.", CarregamentoService.ORDEM_MUDOU)
    }

    @Test
    fun `entrega com linha fora desta ordem nao e ligada nem conta na cobertura`() {
        val linhas = listOf(linhaSql(1, 0, 5.0, "C"))
        fun parcial(ordem: Int) = listOf(NotaPedido(900, 1, 0, 5.0, ordem, 15, 1), NotaPedido(900, -1, -1, 2.0, ordem, 15, 0))
        val gravadas = mutableListOf<Int>()
        val r = CarregamentoService.vincularNotas(7, linhas, parcial(0), 0, { LeituraNota(0, "e") }) { n, _ -> gravadas += n; true }
        assertTrue(gravadas.isEmpty())
        assertEquals(listOf(900), r.conflitos)
        assertTrue(r.vinculadas.isEmpty())
        assertEquals(listOf(1), r.pedidosSemNota)
        assertEquals(listOf("1001"), CarregamentoService.planoDeGeracao(7, linhas, parcial(0)).bloqueados)
        val inteira = listOf(NotaPedido(901, 1, 0, 5.0, 0, 15, 1))
        val ok = CarregamentoService.vincularNotas(7, linhas, inteira, 0, { LeituraNota(0, "e") }) { n, _ -> gravadas += n; true }
        assertEquals(listOf(901), ok.vinculadas)
        assertTrue(ok.conflitos.isEmpty())
        assertTrue(CarregamentoService.pedidosSemNota(7, linhas, parcial(7), somenteVinculadas = true).isEmpty())
    }

    @Test
    fun `linha aberta com entrega parcial excluida nao e gerada, vai para bloqueados e a entrega segue fora da cobertura`() {
        val linhas = listOf(linhaSql(1, 0, 5.0))
        val parcial = listOf(NotaPedido(900, 1, 0, 5.0, 0, 15, 1), NotaPedido(900, -1, -1, 2.0, 0, 15, 0))
        val plano = CarregamentoService.planoDeGeracao(7, linhas, parcial)
        assertTrue(plano.aGerar.isEmpty())
        assertEquals(listOf("1001"), plano.bloqueados)
        assertNotNull(plano.recusa())
        assertEquals(listOf(1), CarregamentoService.pedidosSemNota(7, linhas, parcial, somenteVinculadas = true))
        assertEquals(setOf(1 to 0), CarregamentoService.planoDeGeracao(7, linhas, emptyList()).aGerar)
    }

    @Test
    fun `view de entregas traz todas as linhas da entrega e marca as que sao desta ordem`() {
        val e = sql("entregas-pedidos-ordem.sql")
        assertFalse(e.contains("CASE", ignoreCase = true))
        assertTrue(e.contains("r.\"DocEntry\" AS \"OrdemPedidoDocEntry\"") && e.contains("r.\"LineNum\" AS \"OrdemPedidoLinha\""))
        assertTrue(e.contains("WHERE i.\"CANCELED\" = 'N' AND EXISTS ("))
        assertTrue(e.contains("LEFT JOIN \"RDR1\" r ON l.\"BaseType\" = 17"))
        assertEquals(3, Regex(":U_ORD_CARREGAMENTO").findAll(e).count())
        val lista = e.substringBefore(" FROM ")
        assertEquals(1, Regex("SELECT").findAll(lista).count(), "subconsulta na lista do SELECT: $lista")
    }

    @Test
    fun `lote do pedido casa por DocEntry e BaseLine, e cai em DocEntry e item sem BaseLine`() {
        fun lote(linha: Int?, vararg num: String) = br.andrew.sap.model.sap.BatchesGroupByItemCode().also { it.DocEntry = 5; it.ItemCode = "X"; it.BaseLine = linha
            it.Batches = num.map { n -> br.andrew.sap.model.producao.BatchStock(n, "1") } }
        fun linha(n: Int) = Product("X", "1", "1").also { it.DocEntry = 5; it.LineNum = n }
        val porLinha = listOf(lote(0, "L-A"), lote(1, "L-B"))
        assertEquals("L-A", CarregamentoService.loteDaLinha(porLinha, 5, linha(0))!!.Batches!!.single().BatchNumber)
        assertEquals("L-B", CarregamentoService.loteDaLinha(porLinha, 5, linha(1))!!.Batches!!.single().BatchNumber)
        assertNull(CarregamentoService.loteDaLinha(porLinha, 5, linha(2)))
        assertNull(CarregamentoService.loteDaLinha(porLinha, 6, linha(0)))
        val legado = listOf(lote(null, "L-OLD"))
        assertEquals("L-OLD", CarregamentoService.loteDaLinha(legado, 5, linha(3))!!.Batches!!.single().BatchNumber)
    }

    @Test
    fun `depois de gerar, sobra de cobertura mantem a ordem aberta`() {
        val linhas = listOf(linhaSql(1, 0, 5.0), linhaSql(1, 1, 2.0))
        assertNull(CarregamentoService.pendenciaAposGerar(CarregamentoService.planoDeGeracao(7, linhas, listOf(doc(13, 500, 1, 0, 5.0, 7), doc(13, 500, 1, 1, 2.0, 7))), 0))
        assertEquals("linhas sem nota (pedido/linha 1/1)",
            CarregamentoService.pendenciaAposGerar(CarregamentoService.planoDeGeracao(7, linhas, listOf(doc(13, 500, 1, 0, 5.0, 7))), 0))
        assertEquals("2 retirada(s) de NF de venda futura sem entrega completa",
            CarregamentoService.pendenciaAposGerar(CarregamentoService.planoDeGeracao(7, emptyList(), emptyList()), 2))
    }

    @Test
    fun `linhas a gerar levam deposito, cliente e a view de linhas traz esses campos`() {
        val l = sql("linhas-pedidos-ordem.sql")
        listOf("r.\"WhsCode\"", "o.\"CardCode\"", "o.\"CardName\"", "r.\"ItemCode\"", "o.\"DocStatus\"").forEach { assertTrue(l.contains(it), it) }
        val linha = LinhaPedido(2, 0, 4.0, 1002, "O", "I", "01", "C1", "Cliente")
        assertEquals(listOf("01", "C1", "Cliente"), listOf(linha.WhsCode, linha.CardCode, linha.CardName))
    }

    @Test
    fun `so fecham os pedidos sem linha pendente na releitura do plano`() {
        val linhas = listOf(linhaSql(1, 0, 5.0), linhaSql(2, 0, 3.0), linhaSql(3, 0, 2.0, "C"))
        val plano = CarregamentoService.planoDeGeracao(7, linhas, listOf(doc(13, 500, 1, 0, 5.0, 7), doc(13, 501, 3, 0, 1.0, 7)))
        assertEquals(setOf(2, 3), plano.pedidosPendentes)
        assertEquals(listOf("1"), CarregamentoService.pedidosFechaveis(listOf("1", "2", "3"), plano))
        val tudo = CarregamentoService.planoDeGeracao(7, linhas.take(1), listOf(doc(13, 500, 1, 0, 5.0, 7)))
        assertEquals(listOf("1"), CarregamentoService.pedidosFechaveis(listOf("1"), tudo))
    }

    @Test
    fun `conferencia que falha nao fecha ordem nem pedido, no fonte`() {
        val fonte = java.io.File("src/main/kotlin/br/andrew/sap/controllers/logistica/CarregamentoController.kt").readText()
        assertFalse(fonte.contains("}.getOrNull()\n        if (sobra"))
        assertTrue(fonte.contains("planoFinal == null -> {"))
        assertTrue(fonte.contains("fechamento pendente: não foi possível conferir a cobertura"))
        assertTrue(fonte.contains("fecharPedidos(docEntry, planoFinal?.let { CarregamentoService.pedidosFechaveis(pedidosParaFechar, it.first) }.orEmpty())"))
    }

    @Test
    fun `primeira geracao - a view manda BaseLine igual a LineNum e o lote casa por linha`() {
        assertTrue(sql("ord-carregamento.sql").contains("\"T1\".\"LineNum\" AS \"BaseLine\""))
        val linha = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin().readValue(
            """{"CardCode":"C1","DocumentLines":[],"DocEntry":"5","ItemCode":"X","Quantity":1,"BaseLine":1}""", OrderSales::class.java)
        assertEquals(1, linha.BaseLine?.toInt())
        fun lote(l: Int, n: String) = br.andrew.sap.model.sap.BatchesGroupByItemCode().also { it.DocEntry = 5; it.ItemCode = "X"; it.BaseLine = l
            it.Batches = listOf(br.andrew.sap.model.producao.BatchStock(n, "1")) }
        fun item(n: Int) = Product("X", "1", "1").also { it.DocEntry = 5; it.LineNum = n }
        val lotes = listOf(lote(0, "A"), lote(1, "B"))
        assertEquals(listOf("A", "B"), listOf(0, 1).map { CarregamentoService.loteDaLinha(lotes, 5, item(it))!!.Batches!!.single().BatchNumber })
    }

    @Test
    fun `linha de entrega sem pedido desta ordem vira NaOrdem 0 e -1 no Kotlin`() {
        val m = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()
        val dentro = m.readValue("""{"Tipo":15,"DocEntry":900,"U_faturadoOrdemCarregamento":0,"OrdemPedidoDocEntry":5,"OrdemPedidoLinha":1,"Quantidade":2.5}""", LinhaEntregaPedido::class.java).comoNotaPedido()
        assertEquals(listOf(900, 5, 1, 1, 15), listOf(dentro.DocEntry, dentro.PedidoDocEntry, dentro.PedidoLinha, dentro.NaOrdem, dentro.Tipo))
        val fora = m.readValue("""{"DocEntry":900,"OrdemPedidoDocEntry":null,"OrdemPedidoLinha":null,"Quantidade":1}""", LinhaEntregaPedido::class.java).comoNotaPedido()
        assertEquals(listOf(-1, -1, 0, 15), listOf(fora.PedidoDocEntry, fora.PedidoLinha, fora.NaOrdem, fora.Tipo))
        assertEquals(0, fora.U_faturadoOrdemCarregamento ?: 0)
    }

    @Test
    fun `sem pedido a faturar e sem entrega nao ha o que gerar`() {
        assertTrue(CarregamentoService.nadaParaGerar(0, 0))
        assertFalse(CarregamentoService.nadaParaGerar(1, 0))
        assertFalse(CarregamentoService.nadaParaGerar(0, 2))
        assertEquals("Nenhum pedido com linha aberta para faturar. Use \"Importar notas e entregas do SAP\".", CarregamentoService.NADA_PARA_FATURAR)
    }

    @Test
    fun `LineStatus vem do SAP mas nao volta no payload`() {
        val m = br.andrew.sap.infrastructure.json.JacksonMappers.kotlin()
        val l = m.readValue("""{"ItemCode":"I","Quantity":"1","UnitPrice":"1","LineStatus":"bost_Close"}""", br.andrew.sap.model.sap.documents.base.Product::class.java)
        assertEquals("bost_Close", l.LineStatus)
        assertFalse(m.writeValueAsString(l).contains("LineStatus"))
    }

    @Test
    fun `itens de liberacao levam Pedido X na descricao e pulam fechado`() {
        val aberto = pedido(Cancelled.tNO).also { it.DocumentStatus = DocumentStatus.bost_Open; it.docNum = "80772" }
        val fechado = pedido(Cancelled.tNO).also { it.DocumentStatus = DocumentStatus.bost_Close }
        val itens = CarregamentoService.itensDeLiberacao(listOf(fechado, aberto), 5, org.mockito.Mockito.mock(br.andrew.sap.services.documents.OrdersService::class.java), emptySet())
        assertEquals(listOf("Pedido 80772"), itens.map { it.descricao })
    }

    private fun sql(nome: String) = view(nome).replace(Regex("\\s+"), " ")

    private fun semAlvo(a: String) = "AND NOT ($a.\"LineStatus\" = 'C' AND IFNULL($a.\"TargetType\", -1) = -1)"

    @Test
    fun `views que listam pedidos da ordem filtram cancelado e linha fechada sem documento`() {
        mapOf("docentry-ordem-carregamento.sql" to ("o.\"CANCELED\" = 'N'" to "r"), "linhas-pedidos-ordem.sql" to ("o.\"CANCELED\" = 'N'" to "r"),
            "pedidoeestoque.sql" to ("o.\"CANCELED\" = 'N'" to "r"), "ord-carregamento.sql" to ("\"T0\".\"CANCELED\" = 'N'" to "\"T1\"")).forEach { (nome, f) ->
            val texto = sql(nome)
            assertEquals(1, Regex("CANCELED").findAll(texto).count(), nome)
            assertTrue(texto.trim().endsWith("AND ${f.first} ${semAlvo(f.second)}"), nome)
            assertEquals(1, Regex("\"LineStatus\" = 'C'").findAll(texto).count(), nome)
            assertFalse(texto.substringAfter(" WHERE ").contains("DocStatus"), nome)
        }
    }

    @Test
    fun `view de notas dos pedidos nao filtra linha fechada, fechado faturado continua contando`() {
        assertFalse(sql("notas-pedidos-ordem.sql").contains("LineStatus"))
    }

    @Test
    fun `peso da ordem exclui cancelado e linha fechada sem documento e mantem o OR entre parenteses`() {
        val texto = sql("peso-ordem-carregamento.sql")
        assertTrue(texto.contains("WHERE \"DocEntry\" NOT IN (SELECT \"DocEntry\" FROM ORDR WHERE \"CANCELED\" = 'Y') " +
            "AND NOT (\"LineStatus\" = 'C' AND IFNULL(\"TargetType\", -1) = -1) " +
            "AND (\"U_ORD_CARREGAMENTO\" = :p1 OR"), texto)
        assertTrue(texto.contains("OR \"U_ORD_CARREGAMENTO\" = :p20) GROUP BY"), texto)
        assertEquals(1, Regex("CANCELED").findAll(texto).count())
    }

    @Test
    fun `views da ordem devolvem o codigo da utilizacao e nenhuma view le a OUSG`() {
        assertTrue(sql("ord-carregamento.sql").contains("\"T1\".\"Usage\""))
        assertTrue(sql("ord-carregamento-faturas.sql").contains("i.\"Usage\""))
        val views = java.nio.file.Files.walk(java.nio.file.Paths.get("src/main/resources/views")).use { it.filter { p -> p.toString().endsWith(".sql") }.toList() }
        assertTrue(views.isNotEmpty())
        views.forEach { assertFalse(java.nio.file.Files.readString(it).contains("OUSG"), it.toString()) }
    }

    @Test
    fun `linha aberta com documento de destino fica fora do PATCH e as outras vinculam`() {
        fun linha(n: Int) = Product("ITEM$n", "10", "1").also { it.DocEntry = 1; it.LineNum = n; it.LineStatus = "bost_Open"; it.U_ORD_CARREGAMENTO = 5 }
        fun p(vararg l: DocumentLines) = OrderSales("C1", "2026-12-01", l.toList()).also { it.DocEntry = "1"; it.Cancelled = Cancelled.tNO; it.DocumentStatus = DocumentStatus.bost_Open }
        val comDestino = setOf(1 to 0, 2 to 5)
        val misto = p(linha(0), linha(1), linha(2))
        listOf(CarregamentoService.vinculoDoPedido(misto, "44", comDestino), CarregamentoService.liberacaoDoPedido(misto, 5, comDestino)).forEach {
            assertEquals(listOf(1, 2), it!!.DocumentLines.map { l -> l.LineNum })
        }
        assertNull(CarregamentoService.vinculoDoPedido(p(linha(0)), "44", comDestino))
        assertNull(CarregamentoService.liberacaoDoPedido(p(linha(0)), 5, comDestino))
        assertEquals(listOf(0), CarregamentoService.vinculoDoPedido(p(linha(0)), "44", emptySet())!!.DocumentLines.map { it.LineNum })
    }

    @Test
    fun `linhasComDestino consulta uma vez, le DocEntry e LineNum e falha com mensagem clara`() {
        val odbc = org.mockito.Mockito.mock(br.andrew.sap.services.odbc.OdbcClient::class.java)
        val service = CarregamentoService(
            org.mockito.Mockito.mock(br.andrew.sap.services.batch.BatchService::class.java),
            org.mockito.Mockito.mock(br.andrew.sap.services.documents.OrdersService::class.java),
            org.mockito.Mockito.mock(br.andrew.sap.services.abstracts.SqlQueriesService::class.java),
            odbc,
            org.mockito.Mockito.mock(br.andrew.sap.services.fiscal.TaxNfeService::class.java),
            org.mockito.Mockito.mock(br.andrew.sap.model.sistema.SapEnvrioment::class.java),
            org.mockito.Mockito.mock(org.springframework.web.client.RestTemplate::class.java),
            org.mockito.Mockito.mock(br.andrew.sap.services.security.AuthService::class.java),
            CarregamentoUtilizacoes(listOf(9)),
        )
        assertEquals(emptySet<Pair<Int, Int>>(), service.linhasComDestino(listOf()))
        org.mockito.Mockito.verifyNoInteractions(odbc)

        val params = org.mockito.kotlin.argumentCaptor<Map<String, Any?>>()
        val limite = org.mockito.kotlin.argumentCaptor<Int>()
        org.mockito.kotlin.whenever(odbc.consultar(org.mockito.kotlin.any(), params.capture(), limite.capture()))
            .thenReturn(br.andrew.sap.services.odbc.QueryResponse(rows = listOf(mapOf("DocEntry" to 10, "LineNum" to "0"), mapOf("DocEntry" to 11.0, "LineNum" to 2))))
        assertEquals(setOf(10 to 0, 11 to 2), service.linhasComDestino(listOf(10, 11, 12)))
        assertEquals(listOf(10, 11, 12), params.firstValue["pedidos"])
        assertEquals(10000, limite.firstValue)

        org.mockito.kotlin.whenever(odbc.consultar(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenThrow(RuntimeException("fora"))
        val erro = assertThrows(Exception::class.java) { service.linhasComDestino(listOf(10)) }
        assertTrue(erro.message!!.contains("sap-odbc indisponivel"), erro.message)
    }

    @Test
    fun `lista de pedidos esconde linha com documento de destino`() {
        val sql = ClassPathResource("odbc/carregamento-pedidos.sql").inputStream.bufferedReader().readText()
        assertTrue(sql.contains("AND IFNULL(d.\"TargetType\", -1) = -1"))
        assertTrue(sql.contains("d.\"LineStatus\" = 'O'"))
    }

    @Test
    fun `consulta de linhas com destino le linha aberta ou fechada com TargetType da RDR1`() {
        val sql = br.andrew.sap.services.odbc.SqlResource.carregar("odbc/linhas-com-destino.sql")
        assertTrue(sql.contains("FROM \"RDR1\"") && sql.contains("\"DocEntry\" IN (:pedidos)"))
        assertFalse(sql.contains("LineStatus"))
        assertTrue(sql.contains("IFNULL(\"TargetType\", -1) <> -1"))
        assertFalse(sql.contains("--"))
    }

    private fun pedidoComLinha(docEntry: Int, ordem: Int?, status: String = "bost_Open") = OrderSales("C1", "2026-12-01", listOf(
        Product("I", "1", "1").also { it.DocEntry = docEntry; it.LineNum = 0; it.LineStatus = status; it.U_ORD_CARREGAMENTO = ordem })).also {
        it.DocEntry = docEntry.toString(); it.docNum = "8$docEntry"; it.Cancelled = Cancelled.tNO; it.DocumentStatus = DocumentStatus.bost_Open }

    @Test
    fun `liberacao em lote (cancelar) pula linha com destino`() {
        val svc = org.mockito.Mockito.mock(br.andrew.sap.services.documents.OrdersService::class.java)
        val p = pedidoComLinha(7, 5)
        assertEquals(1, CarregamentoService.itensDeLiberacao(listOf(p), 5, svc, emptySet()).size)
        assertEquals(0, CarregamentoService.itensDeLiberacao(listOf(p), 5, svc, setOf(7 to 0)).size)
    }

    @Test
    fun `pedido so nao pode sair da ordem se linha vinculada a ela, aberta ou fechada pelo destino, tem destino`() {
        val destino = setOf(7 to 0)
        assertEquals(listOf("87"), CarregamentoService.pedidosNaoLiberaveis(listOf(pedidoComLinha(7, 5)), 5, destino).map { it.docNum })
        assertEquals(0, CarregamentoService.pedidosNaoLiberaveis(listOf(pedidoComLinha(7, 5)), 5, emptySet()).size)
        assertEquals(0, CarregamentoService.pedidosNaoLiberaveis(listOf(pedidoComLinha(7, 9)), 5, destino).size)
        //Linha fechada por faturamento/entrega (tem destino) tambem recusa; fechada sem destino nao.
        assertEquals(listOf("87"), CarregamentoService.pedidosNaoLiberaveis(listOf(pedidoComLinha(7, 5, "bost_Close")), 5, destino).map { it.docNum })
        assertEquals(0, CarregamentoService.pedidosNaoLiberaveis(listOf(pedidoComLinha(7, 5, "bost_Close")), 5, emptySet()).size)
        //O PATCH continua so com linha aberta e sem destino: linha fechada com destino no conjunto nao muda cancelar/devolver.
        assertNull(CarregamentoService.liberacaoDoPedido(pedidoComLinha(7, 5, "bost_Close"), 5, destino))
        assertEquals(0, CarregamentoService.pedidosNaoLiberaveis(listOf(pedidoComLinha(7, 5).also { it.Cancelled = Cancelled.tYES }), 5, destino).size)
    }
}
