package br.andrew.sap.services.logistica
import br.andrew.sap.infrastructure.takeSemCortarSurrogate
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.logistica.Carregamento
import br.andrew.sap.model.logistica.PedidoUpdate
import br.andrew.sap.model.logistica.PedidoUpdateLine
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.sistema.SequenceCode
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.services.batch.BatchItem
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.OrdersService
import org.springframework.data.domain.Page
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.model.logistica.CarregamentoLinha
import br.andrew.sap.model.logistica.EntregaFaturaReserva
import br.andrew.sap.model.logistica.LinhaFaturaReserva
import br.andrew.sap.model.logistica.RetiradaFatura
import br.andrew.sap.model.producao.BatchStock
import br.andrew.sap.model.sap.BatchesGroupByItemCode
import br.andrew.sap.model.sap.documents.Delivery
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.AdditionalExpenses
import br.andrew.sap.services.fiscal.TaxNfeService
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import java.math.BigDecimal
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.math.RoundingMode

@Service
class CarregamentoService(val batchService: BatchService, val pedidoVendaService : OrdersService, val sqlQueriesService : SqlQueriesService, val odbc: OdbcClient, val taxNfeService: TaxNfeService, env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService,
    private val utilizacoes: CarregamentoUtilizacoes) :
    EntitiesService<Carregamento>(env, restTemplate, authService) {

    override fun path(): String {
        return "/b1s/v1/ORD_CARREGAMENTO"
    }

    /**
     * (DocEntry, LineNum) das linhas dos pedidos (abertas ou fechadas por faturamento/entrega) que ja tem documento de destino (odbc/linhas-com-destino.sql).
     * O SAP recusa alterar o U_ORD_CARREGAMENTO delas. Se a consulta falha, o salvar para: mandar as linhas sem saber
     * quais o SAP recusa derrubaria o lote inteiro.
     */
    fun linhasComDestino(pedidos: List<Int>): Set<Pair<Int, Int>> {
        if (pedidos.isEmpty()) return emptySet()
        val linhas = try {
            odbc.consultar(SqlResource.carregar("odbc/linhas-com-destino.sql"), mapOf("pedidos" to pedidos), 10000)
                .also { check(!it.truncated) { "resultado acima do limite de 10000 linhas" } }.rows
        } catch (e: Exception) {
            throw Exception("Nao foi possivel conferir no SAP quais linhas dos pedidos ja tem documento de destino (sap-odbc indisponivel); nada foi vinculado. Tente novamente.", e)
        }
        return linhas.map { it["DocEntry"].toString().toDouble().toInt() to it["LineNum"].toString().toDouble().toInt() }.toSet()
    }

    /** Filiais que calculam o ICMS desonerado. Opcional so para os testes que montam o service na mao (ai vale qualquer filial). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var impostos: br.andrew.sap.model.impostos.ImpostosDesonerados? = null

    /** Pedidos que o SAP nao deixa mais alterar (ver [faturadoEmParteComDesonerado]), nas filiais que calculam o desonerado. */
    fun faturadosEmParte(pedidos: List<OrderSales>, comDestino: Set<Pair<Int, Int>>): List<OrderSales> = pedidos.filter { p ->
        faturadoEmParteComDesonerado(p, comDestino) && impostos?.let { p.getBPL_IDAssignedToInvoice().toIntOrNull() in it.filiais } != false
    }

    /**
     * Pedidos que sairiam de outra ordem ainda ativa, com o numero dela. Contam so as linhas que o vinculo mudaria: a ja faturada pela outra
     * ordem fica nela, entao o resto do pedido pode ir em uma ordem nova. Ordem Fechada, Cancelada, que Falhou ou que nao existe nao segura.
     */
    fun emOutraOrdemAtiva(pedidos: List<OrderSales>, ordem: Int?, comDestino: Set<Pair<Int, Int>>): List<Pair<OrderSales, Int>> {
        val vinculos = pedidos.flatMap { p ->
            linhasAlteraveis(p, comDestino).mapNotNull { it.U_ORD_CARREGAMENTO }.filter { it > 0 && it != ordem }.distinct().map { p to it }
        }
        if (vinculos.isEmpty()) return emptyList()
        val ativas = odbc.consultar(SqlResource.carregar("odbc/ordens-carregamento-ativas.sql"),
            mapOf("ordens" to vinculos.map { it.second }.distinct()), 10000).rows.map { inteiro(it["DocEntry"]) }.toSet()
        return vinculos.filter { it.second in ativas }
    }

    /** Quantidade em ordens Abertas de todos os itens, numa consulta (odbc/estoque-em-carregamento.sql). */
    fun estoqueEmCarregamentoPorItem(): Map<String, Double> =
        odbc.consultar(SqlResource.carregar("odbc/estoque-em-carregamento.sql"), emptyMap(), 10000).rows
            .associate { it["ItemCode"].toString() to decimal(it["Quantidade"]).toDouble() }

    /**
     * PIX pago de cada pedido, numa consulta so (odbc/carregamento-pix-pago.sql). Pedido sem PIX pago nao
     * aparece no mapa. Mesmos criterios da trava SBO_SP_VALIDACAO_FINANCEIRA.
     */
    fun pixPagosPorPedido(pedidos: List<Int>): Map<Int, List<PixPagoDoPedido>> {
        if (pedidos.isEmpty()) return emptyMap()
        return odbc.consultar(SqlResource.carregar("odbc/carregamento-pix-pago.sql"), mapOf("pedidos" to pedidos), 10000).rows
            .groupBy { it["Pedido"].toString().toInt() }
            .mapValues { (_, pix) ->
                pix.map { PixPagoDoPedido(it["DocEntry"].toString().toInt(), it["DocNum"].toString().toInt(), decimal(it["Saldo"])) }
            }
    }

    /** Frete ja cobrado por pedido (odbc/frete-cobrado-pedidos.sql). Pedido que o SAP nao devolveu fica fora do mapa: quem usa nao pode supor zero. */
    fun fretesCobrados(pedidos: List<Int>): Map<Int, FreteCobrado> {
        if (pedidos.isEmpty()) return emptyMap()
        val resposta = odbc.consultar(SqlResource.carregar("odbc/frete-cobrado-pedidos.sql"), mapOf("pedidos" to pedidos), 10000)
        check(!resposta.truncated) { "resultado acima do limite de 10000 linhas" }
        return resposta.rows.associate {
            it["Pedido"].toString().toDouble().toInt() to FreteCobrado(BigDecimal(it["Cobrado"].toString()),
                BigDecimal(it["Misturados"].toString()).signum() > 0)
        }
    }

    /** ICMS desonerado do frete sem valor negociado, por pedido e linha de produto (odbc/frete-desonerado-pedidos.sql). Sem desonerado, fora do mapa. */
    fun fretesDesonerados(pedidos: List<Int>): Map<Int, Map<Int, BigDecimal>> {
        if (pedidos.isEmpty()) return emptyMap()
        val resposta = odbc.consultar(SqlResource.carregar("odbc/frete-desonerado-pedidos.sql"), mapOf("pedidos" to pedidos), 10000)
        check(!resposta.truncated) { "resultado acima do limite de 10000 linhas" }
        return resposta.rows.groupBy { inteiro(it["Pedido"]) }
            .mapValues { (_, linhas) -> linhas.associate { inteiro(it["Linha"]) to BigDecimal(it["Desonerado"].toString()) } }
    }

    fun docEntryPedido(idOrdemCarregamento: Int): List<DocEntry> {
        val parameters = listOf(
            Parameter("U_ORD_CARREGAMENTO", idOrdemCarregamento.toString())
        )
        return sqlQueriesService
            .getAll<DocEntry>("docentry-ordem-carregamento.sql", parameters)
    }


    fun getTotaisPedidoseQuantidade(ordemCarregamento: Int): List<Carregamento> {
        val parameters = listOf(
            Parameter("ordCarregamento", ordemCarregamento) // igual ao do SQL
        )
        val pedidos = sqlQueriesService.execute("pedidoeestoque.sql", parameters)?.tryGetValues<Carregamento>() ?: emptyList()
        return pedidos + sqlQueriesService.getAll<Map<String, Any?>>("pedidoeestoque-faturas.sql", parameters)
            .map { retirada<Carregamento>(it, decimal(it["Retirada"])) }
    }

    /**
     * UsageName das linhas da ordem: o SQLQueries nao le a OUSG (erro 702), entao o nome vem do sap-odbc
     * (odbc/utilizacoes.sql). Se o sap-odbc falhar, a lista sai sem o nome em vez de falhar.
     */
    fun preencherUsageName(linhas: List<OrderSales>): List<OrderSales> {
        if (linhas.none { it.Usage != null }) return linhas
        val nomes = try {
            odbc.consultar(SqlResource.carregar("odbc/utilizacoes.sql"), emptyMap(), 10000).rows
                .associate { it["ID"].toString().toDouble().toInt() to it["Usage"]?.toString() }
        } catch (e: Exception) {
            LoggerFactory.getLogger(CarregamentoService::class.java).warn("Nome das utilizacoes indisponivel, UsageName fica vazio: ${e.message}")
            return linhas
        }
        linhas.forEach { l -> l.Usage?.let { l.UsageName = nomes[it.toInt()] } }
        return linhas
    }

    /** Linhas de fatura de reserva da ordem, no mesmo formato de ord-carregamento.sql. */
    fun faturasDaOrdem(idOrdem: String, restante: Map<Pair<Int, Int>, BigDecimal>? = null): List<OrderSales> {
        fun chave(l: Map<String, Any?>) = l["DocEntry"].toString().toInt() to l["BaseLine"].toString().toInt()
        val linhas = sqlQueriesService.getAll<Map<String, Any?>>("ord-carregamento-faturas.sql", listOf(Parameter("U_ORD_CARREGAMENTO", idOrdem.toInt())))
            .filter { restante == null || chave(it) in restante }
        val saldos = linhas.map { it["DocEntry"].toString().toInt() }.distinct()
            .flatMap { comSaldo(sqlQueriesService.getAll("fatura-reserva-saldo.sql", listOf(Parameter("docEntry", it), Parameter("ordem", idOrdem.toInt())))) }
            .associate { (linha, saldo) -> chaveLinha(linha) to saldo }
        return comFrete(linhas.map { linha ->
            retirada<OrderSales>(linha, restante?.get(chave(linha)) ?: decimal(linha["Retirada"])).also { it.SaldoFatura = saldos[chaveLinha(linha)] }
        })
    }

    /**
     * Faturas de reserva com saldo a entregar, nos filtros da busca de pedidos. Fatura sem
     * localidade aparece em qualquer localidade: nota antiga que ninguem vai preencher.
     * A pagina sai em CarregamentoController.searchFaturas.
     */
    fun searchFaturasReserva(dataInicial: String, dataFinal: String, filial: Int, localidade: String, vendedor: Int?): List<OrderSales> =
        //Uma consulta pelo sap-odbc (odbc/carregamento-faturas.sql) para todas as localidades; a pagina e o saldo saem aqui.
        comSaldo(odbc.consultar(SqlResource.carregar("odbc/carregamento-faturas.sql"),
            parametrosFaturas(dataInicial, dataFinal, filial, localidade, vendedor), 10000).rows)
            .filter { (_, saldo) -> saldo.signum() > 0 }
            .map { (linha, saldo) -> retirada<OrderSales>(linha, saldo).also { it.SaldoFatura = saldo } }
            .let { comFrete(it) }

    /**
     * Frete de cada retirada de NF de venda futura: frete da NF x quantidade / quantidade total da
     * NF, a mesma conta da entrega (EntregaFaturaReserva). Uma consulta para todas as NFs da lista.
     * Cada linha respeita o teto da entrega (o que resta do frete da NF: frete - DrawnTotal). A soma de
     * varias linhas da mesma NF pode passar do teto na tela: quem fecha a conta e a entrega, que depende de
     * quais linhas forem retiradas - e a tela nao sabe isso ao listar.
     */
    private fun comFrete(linhas: List<OrderSales>): List<OrderSales> {
        val docEntries = linhas.mapNotNull { it.DocEntry?.toIntOrNull() }.distinct()
        if (docEntries.isEmpty()) return linhas
        val fretes = odbc.consultar(SqlResource.carregar("odbc/fatura-reserva-frete.sql"), mapOf("docEntries" to docEntries), 10000)
            .rows.associate { it["DocEntry"].toString().toInt() to Triple(decimal(it["Frete"]), decimal(it["Quantidade"]), decimal(it["FreteBaixado"])) }
        linhas.groupBy { it.DocEntry?.toIntOrNull() }.forEach { (docEntry, daNF) ->
            val (frete, total, baixado) = fretes[docEntry] ?: return@forEach
            if (total.signum() <= 0) return@forEach
            //A tela recalcula ao mudar a retirada: manda o unitario sem arredondar e o que resta do frete da NF.
            daNF.forEach { linha ->
                linha.DistribSum = freteExibido(frete, baixado, decimal(linha.Quantity), total).toDouble()
                linha.FreteUnitario = frete.divide(total, 10, java.math.RoundingMode.HALF_UP).toDouble()
                linha.FreteRestante = (frete - baixado).max(BigDecimal.ZERO).toDouble()
            }
        }
        return linhas
    }

    /*
     * O SQLQueries do Service Layer nao aceita conta nem CASE no SELECT ("Invalid SQL syntax"),
     * entao as views de fatura de reserva trazem uma linha por retirada com os valores crus
     * (OpenQty, Retirada, OrdemAberta, PesoLinha/QtdFatura da linha inteira) e a conta sai aqui.
     */

    private inline fun <reified T : Any> retirada(linha: Map<String, Any?>, quantidade: BigDecimal): T =
        OData(LinkedHashMap(linha + mapOf("Quantity" to quantidade, "Weight1" to peso(linha, quantidade),
            "Name" to localidade(linha)))).tryGetValue<T>()

    /**
     * Grava as retiradas de fatura de reserva da ordem (substitui a colecao inteira). O saldo
     * de cada linha e o OpenQty da fatura - ja desconta entrega e devolucao - menos o que
     * outras ordens Abertas reservaram; ordem Fechada ja virou entrega e saiu do OpenQty.
     * shortcut: duas ordens salvas no mesmo instante podem reservar o mesmo saldo; a geracao
     * da entrega confere o OpenQty de novo, entao o pior caso e a nota recusada.
     */
    fun salvarRetiradas(idOrdem: Int, retiradas: List<RetiradaFatura>) =
        gravarRetiradas(idOrdem, prepararRetiradas(idOrdem, retiradas))

    /** So leitura e validacao do saldo (idOrdem 0 = ordem ainda nao criada): roda antes da primeira gravacao do salvar. */
    fun prepararRetiradas(idOrdem: Int, retiradas: List<RetiradaFatura>): List<CarregamentoLinha> =
        retiradas
            .groupBy { it.docEntry to it.lineNum }
            .map { (chave, itens) -> Triple(chave.first, chave.second, itens.sumOf { BigDecimal(it.quantidade.toString()) }) }
            .groupBy { it.first }
            .flatMap { (docEntry, daFatura) ->
                val saldos = comSaldo(sqlQueriesService.getAll("fatura-reserva-saldo.sql", listOf(
                    Parameter("docEntry", docEntry), Parameter("ordem", idOrdem))))
                daFatura.map { (_, lineNum, quantidade) ->
                    val (saldo, disponivel) = saldos.find { (it.first["BaseLine"] as Number).toInt() == lineNum }
                        ?: throw Exception("NF de venda futura DocEntry $docEntry linha $lineNum nao e NF de venda futura valida")
                    if (quantidade.signum() <= 0)
                        throw Exception("Quantidade invalida na NF de venda futura DocEntry $docEntry linha $lineNum")
                    if (quantidade > disponivel)
                        throw Exception("NF de venda futura DocEntry $docEntry linha $lineNum (${saldo["ItemCode"]}): retirada de " +
                            "${quantidade.toPlainString()} maior que o saldo disponivel ${disponivel.toPlainString()}")
                    CarregamentoLinha(
                        U_docEntryFatura = docEntry,
                        U_baseLine = lineNum,
                        U_qtdRetirada = quantidade.toDouble(),
                        U_itemCode = saldo["ItemCode"]?.toString(),
                        U_cardCode = saldo["CardCode"]?.toString(),
                    )
                }
            }

    fun gravarRetiradas(idOrdem: Int, linhas: List<CarregamentoLinha>) {
        updateReplacingCollections(mapOf("ORD_CRG_LINHACollection" to linhas), idOrdem.toString())
    }

    /** Uma entrega (ODLN) por fatura de reserva da ordem. Regras em [EntregaFaturaReserva]. */
    /** Cada entrega com o DocNum da NF de venda futura de origem (para o erro dizer qual foi). */
    fun entregasDaOrdem(carregamento: Carregamento, retiradas: List<CarregamentoLinha> = carregamento.retiradasDeFatura(),
                        lotes: (Int, Product) -> List<BatchStock>): List<Pair<Delivery, Int?>> {
        val mapper = JacksonMappers.kotlin()
        return retiradas
            .groupBy { it.U_docEntryFatura ?: throw Exception("Retirada sem NF de venda futura na ordem ${carregamento.DocEntry}") }
            .map { (docEntryFatura, retiradas) ->
                val fatura = odbc.consultar(SqlResource.carregar("odbc/fatura-reserva-entrega.sql"),
                    mapOf("fatura" to docEntryFatura), 1000).rows
                    .map { mapper.convertValue(it, LinhaFaturaReserva::class.java) }
                val bplId = fatura.firstOrNull()?.BPLId?.toString() ?: ""
                val seqCode = procuraSequenceCode(bplId).firstOrNull()?.SeqCode
                    ?: throw Exception("SeqCode não encontrado para a filial $bplId")
                EntregaFaturaReserva.montar(docEntryFatura, fatura, retiradas, seqCode) { lotes(docEntryFatura, it) }.also {
                    it.comments = observacaoComOrdem(carregamento.DocEntry!!, fatura.first().Observacao,
                        fatura.first().NumeroNF?.let { n -> "Based On A/R Invoices $n." })
                } to fatura.first().NumeroNF
            }
    }

    /**
     * Pedidos da busca do carregamento pelo sap-odbc (odbc/carregamento-pedidos.sql), paginados por
     * pedido. Pelo odbc porque o SQLQueries nao aceita IFNULL(...) LIKE: sem filtro de localidade ou
     * cidade, pedido sem localidade/cidade tambem aparece. Devolve a pagina e se ha mais.
     * Frete escolhido na tela (ver sinaisFrete): com frete lancado (TotalExpns > 0, padrao), sem frete (retirada) ou todos.
     * Nao usa o Incoterms porque na base ele contradiz o frete em ~10% dos pedidos (analise de 2026-11-06, ultimos 6 meses).
     */
    fun searchPedidos(dataInicial: String, dataFinal: String, filial: Int, localidade: String, vendedor: Int?,
                      cidade: String?, pagina: Int, porPagina: Int, sinaisFrete: List<Int>): Pair<List<OrderSales>, Boolean> {
        val rows = odbc.consultar(SqlResource.carregar("odbc/carregamento-pedidos.sql"), parametrosPedidos(dataInicial,
            dataFinal, filial, localidade, vendedor, cidade, pagina, porPagina, utilizacoes.lista, sinaisFrete), 10000).rows
        val total = rows.firstOrNull()?.get("TotalDocumentos")?.toString()?.toIntOrNull() ?: 0
        return rows.map { OData(LinkedHashMap(it)).tryGetValue<OrderSales>() } to (total > Math.multiplyExact(Math.addExact(pagina, 1), porPagina))
    }

    /**
     * Historico da ordem (odbc/carregamento-historico.sql). Cada salvamento grava duas versoes no log
     * (cabecalho e depois as retiradas), entao versoes seguidas com a mesma acao, usuario e cabecalho
     * viram uma so, com o estado da ultima.
     */
    fun historico(idOrdem: Int): List<Map<String, Any?>> =
        agruparHistorico(odbc.consultar(SqlResource.carregar("odbc/carregamento-historico.sql"), mapOf("ordem" to idOrdem), 1000).rows)

    /** Notas e entregas da ordem com o status da NF-e na TaxPlus e dos boletos na BankPlus (odbc/carregamento-notas-status.sql). */
    fun statusNotas(idOrdem: Int): List<Map<String, Any?>> =
        marcaBoleto(odbc.consultar(SqlResource.carregar("odbc/carregamento-notas-status.sql"), mapOf("ordem" to idOrdem), 1000).rows,
            br.andrew.sap.infrastructure.BoletoIdsConfig.ids)

    /**
     * Zip com o DANFE de cada nota/entrega da ordem. Sem chave (nao foi para a SEFAZ) ou falha na
     * TaxPlus vai para erros.txt sem derrubar o resto.
     * shortcut: monta em memoria; uma ordem tem poucas notas. Se passar de dezenas, usar arquivo
     * temporario como NotaFiscalLoteService.zip.
     */
    fun danfes(idOrdem: Int): ByteArray {
        val saida = ByteArrayOutputStream()
        ZipOutputStream(saida).use { zip ->
            val erros = mutableListOf<String>()
            statusNotas(idOrdem).forEach { nota ->
                val docType = (nota["DocType"] as Number).toInt()
                val nome = "${if (docType == DocumentTypes.oDeliveryNotes.value) "entrega" else "nota"}-${nota["Serial"] ?: nota["DocNum"]}"
                if (nota["KeyNfe"]?.toString().isNullOrBlank()) {
                    erros += "$nome: NF-e ainda nao foi para a SEFAZ"
                    return@forEach
                }
                try {
                    val pdf = taxNfeService.pdf(taxNfeService.consultar((nota["DocEntry"] as Number).toInt(), docType))
                    zip.putNextEntry(ZipEntry("$nome.pdf"))
                    zip.write(pdf)
                    zip.closeEntry()
                } catch (t: Throwable) {
                    erros += "$nome: DANFE nao baixado (${t.message})"
                }
            }
            if (erros.isNotEmpty()) {
                zip.putNextEntry(ZipEntry("erros.txt"))
                zip.write(erros.joinToString("\n").toByteArray())
                zip.closeEntry()
            }
        }
        return saida.toByteArray()
    }

    //Leituras da ordem pelo sap-odbc, em paralelo (sao independentes): o SQLQueries do Service Layer paginava ~20 linhas por
    //chamada e reexecutava a consulta a cada pagina.
    //Fila curta + CallerRuns: se as leituras acumularem, quem chamou executa a sua (nada se perde nem cresce sem limite).
    //Depois do shutdown rejeita (CallerRuns descartaria a tarefa em silêncio e o join() ficaria pendurado).
    private val leituras = java.util.concurrent.ThreadPoolExecutor(3, 3, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue(10), { r -> Thread(r, "carregamento-leitura").also { it.isDaemon = true } },
        { r, ex -> if (ex.isShutdown) throw java.util.concurrent.RejectedExecutionException("leituras encerradas")
            r.run() })

    @jakarta.annotation.PreDestroy
    fun encerrarLeituras() { leituras.shutdown() }

    private fun <T> emParalelo(tarefa: () -> T): java.util.concurrent.CompletableFuture<T> =
        java.util.concurrent.CompletableFuture.supplyAsync(tarefa, leituras)

    private fun <T> java.util.concurrent.CompletableFuture<T>.esperar(): T =
        try { join() } catch (e: java.util.concurrent.CompletionException) { throw e.cause ?: e }

    private fun linhasDaOrdemOdbc(arquivo: String, idOrdem: Int, o_que: String): List<Map<String, Any?>> =
        try {
            val resposta = odbc.consultar(SqlResource.carregar("odbc/$arquivo"), mapOf("U_ORD_CARREGAMENTO" to idOrdem.toString()), 10000)
            //O sap-odbc corta em silencio no limite (so marca truncated): ler pela metade levaria a gravar vinculo errado.
            check(!resposta.truncated) { "resultado acima do limite de 10000 linhas" }
            resposta.rows
        } catch (e: Exception) {
            throw Exception("Nao foi possivel ler $o_que da ordem $idOrdem no SAP (sap-odbc): ${e.message}", e)
        }

    /** Linhas de pedido vinculadas a ordem (RDR1.U_ORD_CARREGAMENTO). */
    fun linhasDosPedidos(idOrdem: Int): List<LinhaPedido> =
        linhasDaOrdemOdbc("linhas-pedidos-ordem.sql", idOrdem, "as linhas dos pedidos").map(::linhaPedido)

    /** As tres leituras (linhas, NFs, entregas) ao mesmo tempo: o tempo e o da mais lenta. Falhou uma, falha tudo antes de qualquer gravacao. */
    fun linhasENotas(idOrdem: Int): Pair<List<LinhaPedido>, List<NotaPedido>> {
        val linhas = emParalelo { linhasDosPedidos(idOrdem) }
        //NFs de saida (OINV) e entregas (ODLN) feitas direto do pedido, nao canceladas, baseadas em linhas de pedido DESTA ordem.
        val nfs = emParalelo { linhasDaOrdemOdbc("notas-pedidos-ordem.sql", idOrdem, "as notas").map(::notaPedido) }
        val entregas = emParalelo { linhasDaOrdemOdbc("entregas-pedidos-ordem.sql", idOrdem, "as entregas").map { linhaEntregaPedido(it).comoNotaPedido() } }
        return linhas.esperar() to (nfs.esperar() + entregas.esperar())
    }

    /** O que a geracao de notas deve fazer agora com as linhas da ordem (ver [planoDeGeracao]). */
    fun planoDeGeracao(idOrdem: Int): PlanoDeGeracao = linhasENotas(idOrdem).let { (linhas, notas) -> planoDeGeracao(idOrdem, linhas, notas) }

    /** O que falta entregar das retiradas de fatura de reserva da ordem (consulta so se houver retirada). */
    fun retiradasFaltantes(idOrdem: Int, retiradas: List<CarregamentoLinha>): List<CarregamentoLinha> =
        if (retiradas.isEmpty()) emptyList()
        else retiradasFaltantes(retiradas, sqlQueriesService.getAll("entregas-retiradas-ordem.sql",
            listOf(Parameter("U_ORD_CARREGAMENTO", idOrdem.toString()))))

    /** Linhas de entrega (ODLN ativa) das retiradas da ordem: sem vinculo (candidatas) ou ja ligadas a esta ordem. */
    fun entregasCandidatas(idOrdem: Int, retiradas: List<CarregamentoLinha>): List<EntregaCandidata> =
        if (retiradas.isEmpty()) emptyList()
        else odbc.consultar(SqlResource.carregar("odbc/entregas-candidatas-retiradas-ordem.sql"),
            mapOf("U_ORD_CARREGAMENTO" to idOrdem), 10000).rows.map(::entregaCandidata)

    fun retiradasPendentes(idOrdem: Int, retiradas: List<CarregamentoLinha>): Int = retiradasFaltantes(idOrdem, retiradas).size

    /**
     * Por que a ordem nao pode ser fechada agora (motivo null = pode): le a ordem de novo, nao confia na tela. O ETag
     * da leitura vai no PATCH condicional do fechamento: se algo mudar depois, o SAP responde 412.
     */
    fun validarFechamento(idOrdem: Int): ValidacaoFechamento {
        val (dados, etag) = getByIdComEtag(idOrdem)
        val ordem = dados.tryGetValue<Carregamento>()
        if (ordem.U_Status != "Aberto") return ValidacaoFechamento(mensagemDeFechamento(ordem.U_Status, emptyList(), 0), etag)
        return ValidacaoFechamento(
            mensagemDeFechamento(ordem.U_Status, pedidosSemNota(idOrdem), retiradasPendentes(idOrdem, ordem.retiradasDeFatura())), etag)
    }

    /** Pedidos da ordem com alguma linha ainda nao faturada por inteiro; so NF ja ligada a esta ordem conta (fechamento). */
    fun pedidosSemNota(idOrdem: Int): List<Int> =
        linhasENotas(idOrdem).let { (linhas, notas) -> pedidosSemNota(idOrdem, linhas, notas, somenteVinculadas = true) }

    /** Retiradas ainda sem entrega, no formato das linhas de fatura que o modal de lote ja consome, com a quantidade que FALTA. */
    fun faturasPendentesDaOrdem(idOrdem: Int): List<OrderSales> {
        val faltam = retiradasFaltantes(idOrdem, getById(idOrdem.toString()).tryGetValue<Carregamento>().retiradasDeFatura())
        if (faltam.isEmpty()) return emptyList()
        return preencherUsageName(faturasDaOrdem(idOrdem.toString(), faltam.associate { (it.U_docEntryFatura!! to it.U_baseLine!!) to BigDecimal.valueOf(it.U_qtdRetirada ?: 0.0) }))
    }

    fun procuraSequenceCode(BPLId: String): List<SequenceCode> {
        val parameters = listOf(Parameter("BPLId", BPLId))

        return sqlQueriesService
            .execute("procura-sequence-code.sql", parameters)
            ?.tryGetValues<SequenceCode>()
            ?: emptyList()
    }

    /** [notas] = notas e entregas nao canceladas ligadas a ordem, lidas sob a mesma trava: com alguma, a ordem nao cancela. */
    fun cancelar(id: String, usuario: String, notas: List<Document>, verificar: () -> Unit = {}): Carregamento {
        val docEntry = id.toInt()

        // O portal mantem a trava da ordem e o PATCH do status continua condicional ao ETag lido aqui.
        val (dados, etag) = getByIdComEtag(docEntry)
        val carregamento = dados.tryGetValue<Carregamento>()
        if (carregamento.U_Status !in STATUS_CANCELAVEIS)
            throw CancelamentoRecusadoException("A ordem $id está com o status ${carregamento.U_Status ?: "vazio"} e não pode ser cancelada. Recarregue a página.")
        if (notas.isNotEmpty())
            throw CancelamentoRecusadoException("A ordem $id já tem nota ou entrega emitida (${notas.mapNotNull { it.docNum }.distinct().joinToString()}) " +
                "e não pode ser cancelada. Recarregue a página.")

        val pedidosDaOrdem = docEntryPedido(docEntry).map { pedidoVendaService.getById(it.DocEntry.toString()).tryGetValue<OrderSales>() }
        //Linha ja faturada/entregue o SAP nao deixa alterar: cancelar a ordem so pula essas linhas.
        val comDestino = linhasComDestino(pedidosDaOrdem.mapNotNull { it.DocEntry?.toIntOrNull() })
        //Antes da primeira gravacao, e so os que o cancelamento alteraria: o pedido sem linha a liberar nao impede cancelar.
        val travados = faturadosEmParte(pedidosDaOrdem.filter { liberacaoDoPedido(it, docEntry, comDestino) != null }, comDestino)
        if (travados.isNotEmpty()) throw CancelamentoRecusadoException(avisoCancelarFaturado(docEntry, travados))
        val itensRemover = itensDeLiberacao(pedidosDaOrdem, docEntry, pedidoVendaService, comDestino)

        if (itensRemover.isNotEmpty()) {
            verificar()
            batchService.run(BatchList().also { l -> itensRemover.forEach { l.add(it) } })
        }

        //So os campos que o cancelamento muda: o objeto lido reenviaria campos como U_custoFrete (valor antigo ou
        //null) e, sem LineId, acrescentaria as linhas de novo. As retiradas ficam como historico: ordem Cancelada
        //nao conta no saldo da fatura. Condicional ao ETag da leitura (sem ETag do SAP grava sem condicao); 412 = a
        //ordem mudou nesse meio tempo, sem desfazer a liberacao dos pedidos.
        verificar()
        if (!updateIfMatch(camposDoCancelamento(usuario), id, etag)) throw ConflitoDeVersaoException()
        carregamento.U_Status = "Cancelado"
        carregamento.U_usuario = usuario
        carregamento.U_acao = "Cancelada"

        return carregamento
    }


    fun preencherTotais(page: Page<Carregamento>): Page<Carregamento> {
        val ordens = page.content

        val ids = ordens.mapNotNull { it.DocEntry }
        if (ids.isEmpty()) {
            return page
        }

        val parameters = mutableListOf<Parameter>()
        val totalParams = 20
        val lastId = ids.last()

        for (i in 0 until totalParams) {
            val idParaBusca = if (i < ids.size) ids[i] else lastId
            parameters.add(Parameter("p${i + 1}", idParaBusca.toString()))
        }

        //Pedidos e faturas de reserva da mesma ordem vem em linhas separadas: soma as duas.
        val pedidos: List<Map<String, Any?>> = sqlQueriesService.execute("peso-ordem-carregamento.sql", parameters)
            ?.tryGetValues<Map<String, Any?>>() ?: emptyList()
        val faturas = sqlQueriesService.getAll<Map<String, Any?>>("peso-ordem-carregamento-faturas.sql", parameters)
            .groupBy { it["DocEntry"] }
            .map { (docEntry, retiradas) -> mapOf(
                "DocEntry" to docEntry,
                "Weight1" to retiradas.sumOf { peso(it, decimal(it["Retirada"])) },
                "docEntryQuantity" to retiradas.map { it["Fatura"] }.distinct().size) }
        val porOrdem = (pedidos + faturas).groupBy { it["DocEntry"].toString().toIntOrNull() }

        ordens.forEach { ordem ->
            val dadosExtras = porOrdem[ordem.DocEntry].orEmpty()
            ordem.Weight1 = dadosExtras.sumOf { (it["Weight1"] as? Number)?.toDouble() ?: 0.0 }
            ordem.docEntryQuantity = dadosExtras.sumOf { (it["docEntryQuantity"] as? Number)?.toInt() ?: 0 }
        }

        return page
    }

    companion object {
        /** EhBoleto: a forma da NF esta em boleto.ids (a lista que so o back conhece). Entrega (15) nao tem boleto. */
        fun marcaBoleto(linhas: List<Map<String, Any?>>, boletoIds: List<String>): List<Map<String, Any?>> =
            linhas.map { it + ("EhBoleto" to ((it["DocType"] as? Number)?.toInt() == 13 && it["FormaPagamento"] in boletoIds)) }

        //Data e hora (minuto) entram na chave: dois salvamentos iguais em minutos diferentes nao se juntam.
        private val CAMPOS_HISTORICO = listOf("Status", "Usuario", "Acao", "Placa", "Motorista", "Transportadora",
            "Capacidade", "UpdateDate", "UpdateTime")

        const val EM_ANDAMENTO = " em andamento"

        internal fun agruparHistorico(versoes: List<Map<String, Any?>>): List<Map<String, Any?>> {
            val linhas = versoes.fold(mutableListOf<Map<String, Any?>>()) { acc, v ->
                val anterior = acc.lastOrNull()
                if (anterior != null && CAMPOS_HISTORICO.all { anterior[it]?.toString() == v[it]?.toString() }) acc[acc.lastIndex] = v
                else acc.add(v)
                acc
            }
            //"Criacao/Alteracao em andamento" so some quando a linha seguinte e o fim da MESMA operacao (sucesso ou
            //recusa). Se a operacao caiu no meio, ou nao conseguiu registrar o fim, a tentativa continua no
            //historico - mesmo que outra acao venha depois - e nao diz que deu certo.
            return linhas.filterIndexed { i, v ->
                val acao = v["Acao"]?.toString().orEmpty()
                if (!acao.endsWith(EM_ANDAMENTO)) return@filterIndexed true
                val seguinte = linhas.getOrNull(i + 1)?.get("Acao")?.toString().orEmpty()
                val terminou = if (acao.startsWith("Criação")) seguinte == "Criada" || seguinte.startsWith("Falhou")
                    else seguinte == "Alterada" || seguinte.startsWith("Alteração recusada")
                !terminou
            }
        }

        /** Frete proporcional da retirada, limitado ao que resta do frete da NF (frete - baixado), como a entrega. */
        internal fun freteExibido(frete: BigDecimal, baixado: BigDecimal, quantidade: BigDecimal, total: BigDecimal): BigDecimal =
            freteProporcional(frete, quantidade, total).min((frete - baixado).max(BigDecimal.ZERO))

        internal fun freteProporcional(frete: BigDecimal, quantidade: BigDecimal, quantidadeNF: BigDecimal): BigDecimal =
            frete.multiply(quantidade).divide(quantidadeNF, 2, java.math.RoundingMode.HALF_UP)

        /**
         * Observacao da nota/entrega gerada pela ordem: "Ordem de carregamento N." na frente do texto
         * do documento de origem (instrucao de entrega), que o SAP copiaria sozinho se o campo fosse
         * vazio, + a referencia ao documento de origem ("Based On ..."), que o SAP so poe com o campo
         * vazio. Comments tem 254 caracteres: se nao couber, corta o texto do meio, nunca a ordem nem a
         * referencia.
         */
        fun observacaoComOrdem(ordem: Int, original: String?, baseadoEm: String? = null): String {
            val ordemTexto = "Ordem de carregamento $ordem."
            val espaco = 254 - ordemTexto.length - (baseadoEm?.let { it.length + 1 } ?: 0) - 1
            val meio = original?.trim()?.takeSemCortarSurrogate(espaco)?.takeIf { it.isNotEmpty() }
            return listOfNotNull(ordemTexto, meio, baseadoEm).joinToString(" ").takeSemCortarSurrogate(254)
        }

        const val MAX_LOCALIDADES = 10
        /** Last page of the order search; beyond it the request is refused (400). */
        const val MAX_PAGINA = 1_000_000

        //Pedido cancelado ou fechado no SAP nao aceita PATCH (ORDR.DocTotal/DiscPrcnt, ODBC -1029): nao ha o que vincular nem liberar.
        //Fechado continua contando no faturamento (as views nao o filtram); so deixa de ser alterado.
        //Linha fechada de pedido aberto tambem fica fora do PATCH (mantem o vinculo; as views a filtram).
        internal fun vinculoDoPedido(order: OrderSales, ordem: String?, comDestino: Set<Pair<Int, Int>>): PedidoUpdate? {
            val abertas = linhasAlteraveis(order, comDestino)
            if (abertas.isEmpty()) return null
            return PedidoUpdate(order.DocEntry.toString(), abertas.map { PedidoUpdateLine(it.DocEntry!!, it.LineNum!!, ordem) }, order.docNum)
        }

        //Linha aberta que ja tem documento de destino (ex.: faturada e devolvida em parte) o SAP recusa alterar (-1029):
        //fica de fora (o Service Layer nao expoe o destino; vem de [linhasComDestino]), as outras vinculam normalmente.
        private fun linhasAlteraveis(order: OrderSales, comDestino: Set<Pair<Int, Int>>): List<DocumentLines> =
            if (order.Cancelled == Cancelled.tYES || order.DocumentStatus == DocumentStatus.bost_Close) emptyList()
            else order.DocumentLines.filter { it.LineStatus != DocumentStatus.bost_Close.typeName && (it.DocEntry!! to it.LineNum!!) !in comDestino }

        /**
         * Pedidos que o vinculo alteraria e cujo total mudaria com isso (ver [totalMudaria]). So vale para o pedido que entra: o que ja
         * esta na ordem pode ficar, sair e ser faturado. Nao depende da utilizacao: `carregamento.utilizacoes` so filtra a busca.
         */
        internal fun comDescontoEFrete(pedidos: List<OrderSales>, comDestino: Set<Pair<Int, Int>>): List<OrderSales> =
            pedidos.filter { linhasAlteraveis(it, comDestino).isNotEmpty() && totalMudaria(it) }

        /**
         * Com desconto no cabecalho e frete, qualquer alteracao faz o SAP aumentar o desconto: 549,10 -> 533,69 -> 510,77 em HOMOLOG. O
         * calculo do ICMS desonerado tambem deixa um resto no desconto, que cresce com a quantidade (1,17 em 47.520 unidades): ate a
         * folga da trava 88 e pedido comum. Desconto que nao da para ler nao conta como zero.
         */
        private fun totalMudaria(pedido: OrderSales): Boolean {
            if (pedido.documentAdditionalExpenses.none { it.LineTotal != 0.0 }) return false
            val desconto = descontoLido(pedido) ?: return true
            return desconto.abs() > RESIDUO_DO_DESCONTO.max(toleranciaDoTotal(pedido))
        }

        private fun descontoLido(pedido: OrderSales): BigDecimal? = pedido.totalDiscount?.trim()?.toBigDecimalOrNull()

        internal fun avisoDescontoEFrete(pedidos: List<OrderSales>): String {
            val comDesconto = pedidos.filter { descontoLido(it) != null }
            val um = pedidos.size == 1
            if (comDesconto.isEmpty()) return "Não foi possível conferir no SAP o desconto d${nomes(pedidos)}, e o total ${if (um) "dele" else "deles"} poderia mudar ao " +
                "entrar na ordem de carregamento. Nada foi gravado. Tente de novo; se continuar, procure a Tecnologia."
            return "${nomes(comDesconto).replaceFirstChar(Char::uppercase)} " +
                if (comDesconto.size == 1) "tem desconto no cabeçalho e frete, e o total dele mudaria ao entrar na ordem de carregamento. Nada foi gravado. " +
                    "Retire este pedido da ordem e fature-o diretamente no SAP, conferindo o total."
                else "têm desconto no cabeçalho e frete, e o total deles mudaria ao entrar na ordem de carregamento. Nada foi gravado. " +
                    "Retire estes pedidos da ordem e fature-os diretamente no SAP, conferindo o total."
        }

        internal fun avisoEmOutraOrdem(pedidos: List<Pair<OrderSales, Int>>): String =
            pedidos.joinToString(" ") { (p, ordem) -> "O Pedido ${p.docNum ?: p.DocEntry} já está na ordem de carregamento $ordem." } +
                " Nada foi gravado. Atualize a busca de pedidos ou retire o pedido da outra ordem antes de incluir nesta."

        /**
         * Percentual de desconto de cabecalho da nota, sempre enviado: sem ele o SAP herda o do pedido, e com adiantamento na nota
         * ainda o recalcula conforme o valor usado. O do pedido pode nao ser o verdadeiro: ao vincular a segunda ordem de
         * carregamento o SAP troca o ICMS desonerado da linha ja faturada por desconto do pedido.
         *
         * Nas filiais que calculam desonerado, o desconto da linha com preco negociado e o que falta para ela chegar no negociado:
         * LineTotal - desonerado - negociado. Da zero no pedido comum, mas nao e zero fixo: quando o codigo de imposto nao abate o
         * desonerado, aplicaDescontoDesonerado poe o valor inteiro no desconto (uns 18%).
         * Nas outras filiais nada e trocado e vale o desconto do pedido. Vale tambem, com o sinal e os centavos dele, na nota que leva o
         * pedido inteiro sem nada trocado (o PIX foi pago pelo DocTotal) e no pedido cujo desconto nao e o que falta para o negociado.
         *
         * null = nao da para saber o desconto certo (linha sem preco negociado, em pedido com o desconto trocado).
         */
        internal fun descontoDaNota(pedido: OrderSales, nota: Document, calculaDesonerado: Boolean): BigDecimal? {
            val doPedido = descontoDoPedido(pedido)
            if (doPedido.signum() == 0) return BigDecimal.ZERO
            if (!calculaDesonerado) return doPedido
            val trocado = pedido.DocumentLines.any(::descontoTrocado)
            if (!trocado && levaTudo(pedido, nota)) return doPedido
            val (negociadas, outras) = nota.DocumentLines.partition { it.temPrecoNegociado() }
            if (trocado && outras.isNotEmpty()) return null
            if (negociadas.isEmpty()) return doPedido
            if (!trocado && pedido.DocumentLines.all { it.temPrecoNegociado() }) {
                val valor = doPedido.multiply(totalLinhas(pedido.DocumentLines) + pedido.totalDespesaAdicional()).movePointLeft(2)
                if ((valor - faltaParaNegociado(pedido.DocumentLines)).abs() > RESIDUO_DO_DESCONTO) return doPedido
            }
            val sobra = faltaParaNegociado(negociadas)
            val base = totalLinhas(nota.DocumentLines) + nota.totalDespesaAdicional()
            if (base.signum() <= 0) return BigDecimal.ZERO
            return percentual(sobra + totalLinhas(outras).multiply(doPedido).movePointLeft(2), base)
        }

        /** Todas as linhas e o frete inteiro: so assim o desconto e o DocTotal do pedido sao os da nota. */
        private fun levaTudo(pedido: OrderSales, nota: Document) = nota.DocumentLines.size == pedido.DocumentLines.size &&
            nota.totalDespesaAdicional().compareTo(pedido.totalDespesaAdicional()) == 0

        private fun faltaParaNegociado(linhas: List<DocumentLines>) =
            (totalLinhas(linhas) - desoneradoDe(linhas) - linhas.sumOf(::negociadoDe)).max(BigDecimal.ZERO)

        /** Linha cujo desonerado o SAP pode ter passado para o desconto do pedido: fechada, ou reaberta com o imposto zerado. */
        private fun descontoTrocado(linha: DocumentLines): Boolean {
            val impostos = linha.LineTaxJurisdictions.filter { it.Unencumbered == "tYES" && it.JurisdictionType == ICMS_DESONERADO }
            return impostos.isNotEmpty() &&
                (linha.LineStatus == DocumentStatus.bost_Close.typeName || impostos.sumOf { decimal(it.TaxAmount) }.signum() == 0)
        }

        /** Tipo de imposto que o SAP deduz do total. O 28 tambem vem marcado, sempre zerado: ali o desonerado esta no desconto do pedido. */
        private const val ICMS_DESONERADO = 25

        /** Diferenca de arredondamento entre o desconto do pedido e o que falta para o negociado (ate 0,09 nos pedidos de 2026). */
        private val RESIDUO_DO_DESCONTO = BigDecimal("0.10")

        /** O valor gravado da o percentual com 6 casas, que o SAP usa na conta; o DiscountPercent dele volta com 4. */
        private fun descontoDoPedido(pedido: OrderSales): BigDecimal {
            val valor = pedido.totalDiscount?.toBigDecimalOrNull()
            val base = totalLinhas(pedido.DocumentLines) + pedido.totalDespesaAdicional()
            return if (valor != null && base.signum() > 0) percentual(valor, base) else decimal(pedido.discountPercent)
        }

        private fun percentual(valor: BigDecimal, base: BigDecimal) = valor.movePointRight(2).divide(base, 6, RoundingMode.HALF_UP)

        private fun totalLinhas(linhas: List<DocumentLines>): BigDecimal =
            linhas.sumOf { it.LineTotal?.let(BigDecimal::valueOf) ?: it.total() }

        private fun DocumentLines.temPrecoNegociado() = (U_preco_negociado ?: 0.0) > 0.0

        private fun negociadoDe(linha: DocumentLines) = linha.totalNegociado().setScale(2, RoundingMode.HALF_UP)

        /** Imposto marcado Unencumbered: o SAP o deduz do total, alem do desconto de cabecalho. */
        private fun abateDesonerado(linha: DocumentLines) = linha.LineTaxJurisdictions.any { it.Unencumbered == "tYES" }

        /**
         * A linha que reabriu porque a nota foi cancelada pode voltar com o imposto marcado e zerado; a nota nova o calcula de novo.
         * Ali o desonerado e o que falta para o preco negociado.
         */
        private fun desoneradoDe(linhas: List<DocumentLines>): BigDecimal = linhas.filter(::abateDesonerado).sumOf { linha ->
            val imposto = linha.LineTaxJurisdictions.filter { it.Unencumbered == "tYES" }.sumOf { decimal(it.TaxAmount) }
            if (imposto.signum() == 0 && linha.temPrecoNegociado() && descontoTrocado(linha)) (totalLinhas(listOf(linha)) - negociadoDe(linha)).max(BigDecimal.ZERO)
            else imposto
        }

        /**
         * A NF e montada como um OrderSales novo, e Document.U_entrega_vf e Int nao nulo (padrao 0): o POST mandava 0 e
         * sobrescrevia o 1 do pedido de entrega de venda futura, que a reclassificacao, a conciliacao e a
         * SBO_SP_VALIDACAO_VENDA_FUTURA exigem. U_venda_futura (nulo, omitido) tambem e copiado quando o pedido tem contrato,
         * para nao depender de o Service Layer herdar do pedido. Uma NF por pedido: nunca mistura contratos.
         * U_conciliar_automatico nao esta no modelo e o UDF da OINV tem padrao "1".
         */
        fun copiarVendaFutura(pedido: br.andrew.sap.model.sap.documents.base.Document, nota: br.andrew.sap.model.sap.documents.base.Document) {
            nota.U_entrega_vf = pedido.U_entrega_vf
            if ((pedido.U_venda_futura ?: 0) > 0) nota.U_venda_futura = pedido.U_venda_futura
        }

        /** Linhas do pedido que esta ordem fatura: vinculadas a ela e ainda abertas (linha fechada nao serve de base de nota). */
        fun linhasParaFaturar(pedido: OrderSales, ordem: Int) =
            pedido.DocumentLines.filter { it.U_ORD_CARREGAMENTO == ordem && it.LineStatus != DocumentStatus.bost_Close.typeName }

        /** Entrega solta (sem vinculo) com alguma linha que nao e de linha de pedido desta ordem: nao e ligada nem conta na cobertura. */
        private fun entregasParciais(notas: List<NotaPedido>) =
            notas.filter { it.NaOrdem == 0 && (it.U_faturadoOrdemCarregamento ?: 0) == 0 }.map { it.Tipo to it.DocEntry }.toSet()

        private fun consideraveis(notas: List<NotaPedido>): List<NotaPedido> =
            entregasParciais(notas).let { fora -> notas.filter { (it.Tipo to it.DocEntry) !in fora } }

        /** Pedidos da ordem que a geracao planejou mas que nao vieram na leitura dos pedidos (a ordem mudou no SAP no meio). */
        fun linhasForaDoLote(aGerar: Set<Pair<Int, Int>>, aFaturar: List<Pair<OrderSales, List<br.andrew.sap.model.sap.documents.base.DocumentLines>>>): Set<Pair<Int, Int>> =
            aGerar - aFaturar.flatMap { (_, l) -> l.map { it.DocEntry!! to it.LineNum!! } }.toSet()

        /**
         * Lote do pedido para uma linha: por DocEntry + BaseLine (= LineNum da linha do pedido) quando o front manda BaseLine;
         * sem BaseLine (payload antigo) cai no DocEntry + ItemCode. Duas linhas do mesmo item recebem lotes diferentes.
         */
        fun loteDaLinha(lotes: List<BatchesGroupByItemCode>, pedidoDocEntry: Int?, linha: br.andrew.sap.model.sap.documents.base.DocumentLines): BatchesGroupByItemCode? {
            val doPedido = lotes.filter { it.DocEntry == pedidoDocEntry }
            return doPedido.find { it.BaseLine != null && it.BaseLine == linha.LineNum && it.ItemCode == linha.ItemCode }
                ?: doPedido.find { it.BaseLine == null && it.ItemCode == linha.ItemCode }
        }

        /** O que ainda falta DEPOIS de gravar notas e entregas (plano lido de novo); null = tudo coberto, pode fechar a ordem. */
        fun pendenciaAposGerar(plano: PlanoDeGeracao, retiradasPendentes: Int): String? =
            listOfNotNull(
                plano.recusa(),
                plano.aGerar.takeIf { it.isNotEmpty() }?.let { "linhas sem nota (pedido/linha ${it.joinToString { (d, l) -> "$d/$l" }})" },
                retiradasPendentes.takeIf { it > 0 }?.let { "$it retirada(s) de NF de venda futura sem entrega completa" },
            ).takeIf { it.isNotEmpty() }?.joinToString("; ")

        /** Pedidos (DocEntry) que podem ser fechados depois de gerar: os que nao tem linha pendente na releitura do plano. */
        fun pedidosFechaveis(pedidos: List<String>, plano: PlanoDeGeracao): List<String> =
            pedidos.filter { it.toIntOrNull() !in plano.pedidosPendentes }

        const val ORDEM_MUDOU = "A ordem mudou no SAP durante a geração, recarregue e tente de novo."

        /** Linhas a faturar (por pedido e linha): so as que o plano manda gerar. */
        fun pedidosParaFaturar(pedidos: List<OrderSales>, ordem: Int, aGerar: Set<Pair<Int, Int>>) =
            pedidos.filter { it.DocumentStatus == DocumentStatus.bost_Open && it.Cancelled != Cancelled.tYES }
                .map { p -> p to linhasParaFaturar(p, ordem).filter { (it.DocEntry!! to it.LineNum!!) in aGerar } }
                .filter { it.second.isNotEmpty() }

        const val NADA_PARA_FATURAR = "Nenhum pedido com linha aberta para faturar. Use \"Importar notas e entregas do SAP\"."

        /**
         * Cobertura por linha, so com NF/entrega JA ligada a esta ordem: coberta quando a soma >= quantidade. Linha nao coberta:
         * com NF/entrega solta no SAP (sem vinculo) = importar antes; sem cobertura e com pedido e linha abertos = gerar; o resto
         * (fechada sem cobertura, ou so parcial) a ordem nao sabe gerar. Linha fechada sem documento nem entra em [linhas].
         */
        fun planoDeGeracao(idOrdem: Int, linhas: List<LinhaPedido>, notas: List<NotaPedido>): PlanoDeGeracao {
            fun soma(vinculo: (Int) -> Boolean) = consideraveis(notas).filter { vinculo(it.U_faturadoOrdemCarregamento ?: 0) }
                .groupBy { it.PedidoDocEntry to it.PedidoLinha }.mapValues { (_, l) -> l.sumOf { BigDecimal.valueOf(it.Quantidade) } }
            val ligado = soma { it == idOrdem }
            val solto = soma { it == 0 }
            //Linha com documento excluido da cobertura (entrega parcial recusada na importacao): nunca se gera a quantidade inteira.
            val comDocExcluido = entregasParciais(notas).let { fora ->
                notas.filter { (it.Tipo to it.DocEntry) in fora && it.NaOrdem == 1 }.map { it.PedidoDocEntry to it.PedidoLinha }.toSet() }
            val aGerar = mutableSetOf<Pair<Int, Int>>()
            val linhasAGerar = mutableListOf<LinhaPedido>()
            val importar = sortedSetOf<String>()
            val bloqueados = sortedSetOf<String>()
            val pendentes = mutableSetOf<Int>()
            linhas.forEach { l ->
                val chave = l.DocEntry to l.LineNum
                val coberto = ligado[chave] ?: BigDecimal.ZERO
                val rotulo = (l.DocNum ?: l.DocEntry).toString()
                when {
                    coberto >= BigDecimal.valueOf(l.Quantity) -> Unit
                    else -> pendentes += l.DocEntry
                }
                when {
                    coberto >= BigDecimal.valueOf(l.Quantity) -> Unit
                    (solto[chave] ?: BigDecimal.ZERO).signum() > 0 -> importar += rotulo
                    l.DocStatus == "O" && l.LineStatus == "O" && coberto.signum() == 0 && chave !in comDocExcluido -> { aGerar += chave; linhasAGerar += l }
                    else -> bloqueados += rotulo
                }
            }
            return PlanoDeGeracao(aGerar, importar.toList(), bloqueados.toList(), linhasAGerar.sortedWith(compareBy({ it.DocEntry }, { it.LineNum })), pendentes)
        }

        /** Sem nota nem entrega a gerar: o lote nao roda e a ordem nao fecha. */
        fun nadaParaGerar(pedidosAFaturar: Int, entregas: Int) = pedidosAFaturar == 0 && entregas == 0

        /**
         * Data de lancamento no mesmo formato da busca (sap-odbc: "2026-09-29T00:00"). O SQLQueries do Service Layer devolve
         * "yyyyMMdd" (20260929), que o front nao entende como data; o que ja vem com separadores fica como esta.
         */
        fun padronizarDocDate(pedidos: List<OrderSales>): List<OrderSales> {
            pedidos.forEach { p ->
                val d = p.docDate
                if (d != null && d.length == 8 && d.all { it.isDigit() }) p.docDate = "${d.substring(0, 4)}-${d.substring(4, 6)}-${d.substring(6, 8)}T00:00"
            }
            return pedidos
        }

        /** Pedidos que a edicao nao pode tirar da ordem: tem linha vinculada a ela (aberta ou ja fechada por faturamento/entrega) com documento de destino. */
        fun pedidosNaoLiberaveis(pedidos: List<OrderSales>, ordem: Int, comDestino: Set<Pair<Int, Int>>): List<OrderSales> =
            pedidos.filter { p ->
                p.Cancelled != Cancelled.tYES && p.DocumentLines.any {
                    it.U_ORD_CARREGAMENTO == ordem && (it.DocEntry!! to it.LineNum!!) in comDestino
                }
            }

        /**
         * Pedido comum com linha com ICMS desonerado ja faturada e outra aberta: em qualquer alteracao o SAP deixa de abater o desonerado
         * da linha faturada, o total ou o desconto muda e as regras de venda recusam. Nenhum corpo de PATCH evita isso.
         */
        internal fun faturadoEmParteComDesonerado(order: br.andrew.sap.model.sap.documents.base.Document, comDestino: Set<Pair<Int, Int>>): Boolean =
            (order.U_venda_futura ?: 0) <= 0 &&
                order.DocumentLines.any { it.LineStatus != DocumentStatus.bost_Close.typeName } &&
                order.DocumentLines.any { l ->
                    l.LineStatus == DocumentStatus.bost_Close.typeName && (l.DocEntry!! to l.LineNum!!) in comDestino &&
                        l.LineTaxJurisdictions.any { it.Unencumbered == "tYES" && it.JurisdictionType == ICMS_DESONERADO }
                }

        private fun nomes(pedidos: List<OrderSales>) =
            (if (pedidos.size == 1) "o Pedido " else "os Pedidos ") + pedidos.joinToString(", ") { it.docNum ?: it.DocEntry.orEmpty() }

        internal fun avisoVincularFaturado(pedidos: List<OrderSales>): String =
            if (pedidos.size == 1) "${nomes(pedidos).replaceFirstChar(Char::uppercase)} já tem produto faturado e o SAP não permite mais colocá-lo em uma ordem de carregamento. " +
                "Nada foi gravado. Retire este pedido da ordem e fature o restante diretamente no SAP, conferindo o frete já cobrado."
            else "${nomes(pedidos).replaceFirstChar(Char::uppercase)} já têm produto faturado e o SAP não permite mais colocá-los em uma ordem de carregamento. " +
                "Nada foi gravado. Retire estes pedidos da ordem e fature o restante diretamente no SAP, conferindo o frete já cobrado."

        /** Retirar da ordem tambem altera o pedido: aqui o usuario precisa mante-lo. */
        internal fun avisoRetirarFaturado(pedidos: List<OrderSales>): String =
            "O SAP não permite mais retirar da ordem ${nomes(pedidos)}: já existe produto faturado. Nada foi gravado. " +
                "Mantenha ${if (pedidos.size == 1) "o pedido" else "os pedidos"} na ordem e gere a nota por aqui; se não conseguir, ou se a mercadoria não for sair, procure a Tecnologia."

        internal fun avisoCancelarFaturado(ordem: Int, pedidos: List<OrderSales>): String =
            "A ordem $ordem não pode ser cancelada pelo portal: ${nomes(pedidos)} ${if (pedidos.size == 1) "teve" else "tiveram"} produto faturado fora dela e " +
                "o SAP não permite mais ${if (pedidos.size == 1) "alterá-lo" else "alterá-los"}. Nada foi alterado. " +
                "Use \"Importar notas e entregas do SAP\" e gere as notas que faltam; se a mercadoria não for sair, procure a Tecnologia e informe o número da ordem e do pedido."

        /** So as linhas da [ordem]: a outra parte do pedido pode estar em outra ordem de carregamento, que a perderia sem aviso. */
        internal fun liberacaoDoPedido(order: OrderSales, ordem: Int, comDestino: Set<Pair<Int, Int>>): PedidoUpdate? {
            val linhas = linhasAlteraveis(order, comDestino).filter { it.U_ORD_CARREGAMENTO == ordem }
            if (linhas.isEmpty()) return null
            return PedidoUpdate(order.DocEntry.toString(), linhas.map { PedidoUpdateLine(it.DocEntry!!, it.LineNum!!, null) }, order.docNum)
        }

        /** Um PATCH por pedido a liberar, com "Pedido X" na frente do erro; cancelado/fechado fica de fora. */
        internal fun itensDeLiberacao(pedidos: List<OrderSales>, ordem: Int, service: OrdersService, comDestino: Set<Pair<Int, Int>>): List<BatchItem> =
            pedidos.mapNotNull { order ->
                liberacaoDoPedido(order, ordem, comDestino)?.also {
                    if (totalMudaria(order)) LoggerFactory.getLogger(CarregamentoService::class.java).warn("Carregamento $ordem - Pedido " +
                        "${order.docNum ?: order.DocEntry} tem desconto no cabecalho e frete: o SAP deve mudar o total dele (${order.DocTotal}) ao sair da ordem")
                }?.let { BatchItem(BatchMethod.PATCH, it, service, descricao = "Pedido ${order.docNum ?: order.DocEntry}") }
            }

        private val STATUS_CANCELAVEIS = setOf("Aberto", "Falhou")

        internal fun camposDoCancelamento(usuario: String): Map<String, Any?> =
            mapOf("U_Status" to "Cancelado", "U_usuario" to usuario, "U_acao" to "Cancelada")

        /**
         * Pedido da ordem so esta faturado quando TODAS as suas linhas desta ordem tem quantidade faturada
         * (soma das linhas de NF baseadas nela, sem cancelada) igual ou maior que a do pedido. NF ligada a outra
         * ordem, ou em [ignorar], nao conta. [somenteVinculadas] (fechamento): so conta NF ja ligada a esta ordem; NF
         * ainda sem vinculo so conta no planejamento do sincronizar-notas, que a vincula.
         */
        fun pedidosSemNota(idOrdem: Int, linhas: List<LinhaPedido>, notas: List<NotaPedido>, ignorar: Set<Pair<Int, Int>> = emptySet(),
                           somenteVinculadas: Boolean = false): List<Int> {
            val faturado = consideraveis(notas)
                .filter { (it.U_faturadoOrdemCarregamento ?: 0).let { v -> v == idOrdem || (v == 0 && !somenteVinculadas) } && (it.Tipo to it.DocEntry) !in ignorar }
                .groupBy { it.PedidoDocEntry to it.PedidoLinha }
                .mapValues { (_, l) -> l.sumOf { BigDecimal.valueOf(it.Quantidade) } }
            return linhas
                .filter { (faturado[it.DocEntry to it.LineNum] ?: BigDecimal.ZERO) < BigDecimal.valueOf(it.Quantity) }
                .map { it.DocEntry }.distinct().sorted()
        }

        /**
         * Retiradas de NF de venda futura (fatura + linha) ainda nao cobertas por entrega: soma da quantidade das
         * linhas de entrega ativas baseadas na fatura/linha < quantidade retirada. Entrega parcial deixa pendente.
         */
        fun retiradasPendentes(retiradas: List<CarregamentoLinha>, entregas: List<EntregaRetirada>): Int =
            retiradasFaltantes(retiradas, entregas).size

        /** O que falta entregar de cada retirada: quantidade retirada menos a ja entregue (so linhas com falta). */
        fun retiradasFaltantes(retiradas: List<CarregamentoLinha>, entregas: List<EntregaRetirada>): List<CarregamentoLinha> {
            val entregue = entregas.groupBy { it.Fatura to it.FaturaLinha }
                .mapValues { (_, l) -> l.sumOf { BigDecimal.valueOf(it.Quantidade) } }
            return retiradas.groupBy { it.U_docEntryFatura to it.U_baseLine }.mapNotNull { (chave, l) ->
                val falta = l.sumOf { BigDecimal.valueOf(it.U_qtdRetirada ?: 0.0) } - (entregue[chave] ?: BigDecimal.ZERO)
                if (falta.signum() > 0)
                    CarregamentoLinha(U_docEntryFatura = chave.first, U_baseLine = chave.second, U_qtdRetirada = falta.toDouble(),
                        U_itemCode = l.first().U_itemCode, U_cardCode = l.first().U_cardCode)
                else null
            }
        }

        /**
         * Lotes da entrega das retiradas que faltam: cada linha pendente (NF de venda futura + linha) precisa de um
         * grupo de lotes (BaseType 13) cuja soma seja exatamente a quantidade que falta. null = ok.
         */
        fun validarLotesDasEntregas(faltantes: List<CarregamentoLinha>, lotes: List<BatchesGroupByItemCode>): String? {
            faltantes.forEach { f ->
                val grupo = lotes.find { it.BaseType == DocumentTypes.oInvoices.value && it.DocEntry == f.U_docEntryFatura &&
                    it.BaseLine == f.U_baseLine && (f.U_itemCode == null || it.ItemCode == f.U_itemCode) }
                    ?: return "Informe o lote da NF de venda futura ${f.U_docEntryFatura} linha ${f.U_baseLine}" +
                        "${f.U_itemCode?.let { " ($it)" } ?: ""}: faltam ${BigDecimal.valueOf(f.U_qtdRetirada ?: 0.0).stripTrailingZeros().toPlainString()}."
                val soma = grupo.Batches.orEmpty().sumOf { BigDecimal(it.Quantity.toString()) }
                val falta = BigDecimal.valueOf(f.U_qtdRetirada ?: 0.0)
                if (soma.compareTo(falta) != 0)
                    return "Lotes da NF de venda futura ${f.U_docEntryFatura} linha ${f.U_baseLine}" +
                        "${f.U_itemCode?.let { " ($it)" } ?: ""} somam ${soma.stripTrailingZeros().toPlainString()}, " +
                        "mas a quantidade que falta entregar e ${falta.stripTrailingZeros().toPlainString()}."
            }
            return null
        }

        /** Mensagem de por que a ordem nao pode ser fechada (null = pode). So ordem Aberta e com cobertura completa fecha. */
        fun mensagemDeFechamento(statusAtual: String?, pedidosSemNota: List<Int>, retiradasPendentes: Int): String? = when {
            statusAtual != "Aberto" -> "A ordem esta ${statusAtual ?: "sem status"}; so uma ordem Aberta pode ser fechada."
            pedidosSemNota.isNotEmpty() || retiradasPendentes > 0 -> "Nao da para fechar a ordem: " + listOfNotNull(
                pedidosSemNota.takeIf { it.isNotEmpty() }?.let { "pedidos sem nota completa (DocEntry ${it.joinToString()})" },
                retiradasPendentes.takeIf { it > 0 }?.let { "$it retirada(s) de NF de venda futura sem entrega completa" },
            ).joinToString(" e ") + "."
            else -> null
        }

        /**
         * Notas emitidas direto no SAP: grava U_faturadoOrdemCarregamento = ordem. Antes de gravar le a nota de novo
         * ([lerAtual]): se outra ordem ligou nela no meio tempo (NF consolidada), vira conflito e nao e sobrescrita.
         * Nota ja ligada a esta ordem nao e regravada: rodar de novo nao muda nada.
         */
        fun vincularNotas(idOrdem: Int, linhas: List<LinhaPedido>, notas: List<NotaPedido>, faturasReservaPendentes: Int,
                          lerAtual: (Int) -> LeituraNota, gravar: (Int, String?) -> Boolean): SincronizacaoNotas {
            val parciais = entregasParciais(notas).map { it.second }
            val situacao = consideraveis(notas).groupBy { it.DocEntry }.mapValues { (_, l) -> l.first().U_faturadoOrdemCarregamento ?: 0 }
            val vinculadas = mutableListOf<Int>()
            val jaVinculadas = situacao.filterValues { it == idOrdem }.keys.sorted().toMutableList()
            val conflitos = (situacao.filterValues { it != 0 && it != idOrdem }.keys + parciais).sorted().toMutableList()
            situacao.filterValues { it == 0 }.keys.sorted().forEach { nota ->
                var tentativas = 0
                while (true) {
                    val leitura = lerAtual(nota)
                    when (leitura.vinculo) {
                        0 -> {
                            //412 = alguem gravou entre a leitura e o PATCH: le de novo e classifica.
                            if (gravar(nota, leitura.etag)) { vinculadas += nota; break }
                            check(++tentativas < 3) { "A NF $nota mudou varias vezes durante a sincronizacao; tente de novo." }
                        }
                        idOrdem -> { jaVinculadas += nota; break }
                        else -> { conflitos += nota; break }
                    }
                }
            }
            return SincronizacaoNotas(vinculadas, jaVinculadas.sorted(), conflitos.sorted(),
                pedidosSemNota(idOrdem, linhas, notas, conflitos.map { (notas.firstOrNull()?.Tipo ?: 13) to it }.toSet()), faturasReservaPendentes)
        }

        /**
         * Entregas feitas direto no SAP a partir das NFs de venda futura desta ordem: grava U_faturadoOrdemCarregamento
         * = ordem nas candidatas (sem vinculo), da data mais proxima de [dataOrdem] para a mais distante (empate: menor
         * DocEntry), enquanto o acumulado por retirada (fatura+linha, contando as ja ligadas a esta ordem) nao passa da
         * quantidade retirada. Entrega com QUALQUER linha fora das retiradas da ordem, ou que estouraria alguma, nao e ligada e vai para conflito. Entrega ligada a outra
         * ordem nunca e tocada; se outra ordem a ligar entre a leitura e o PATCH, e ignorada.
         */
        fun vincularEntregas(idOrdem: Int, retiradas: List<CarregamentoLinha>, entregas: List<EntregaCandidata>, dataOrdem: LocalDate,
                             lerAtual: (Int) -> LeituraNota, gravar: (Int, String?) -> Boolean): Pair<List<Int>, List<Int>> {
            val limite = retiradas.groupBy { it.U_docEntryFatura to it.U_baseLine }
                .mapValues { (_, l) -> l.sumOf { BigDecimal.valueOf(it.U_qtdRetirada ?: 0.0) } }
            val acumulado = limite.keys.associateWith { BigDecimal.ZERO }.toMutableMap()
            entregas.filter { it.Vinculo == idOrdem && it.TipoBase == 13 && (it.Fatura to it.FaturaLinha) in limite }.forEach { e ->
                (e.Fatura to e.FaturaLinha).let { acumulado[it] = acumulado.getValue(it) + BigDecimal.valueOf(e.Quantidade) }
            }
            val vinculadas = mutableListOf<Int>()
            val conflitos = mutableListOf<Int>()
            entregas.filter { it.Vinculo == 0 }.groupBy { it.DocEntry }.entries
                .sortedWith(compareBy({ abs(ChronoUnit.DAYS.between(dataOrdem, LocalDate.parse(it.value.first().DocDate.take(10)))) }, { it.key }))
                .forEach { (entrega, linhas) ->
                    val porLinha = linhas.groupBy { (it.Fatura to it.FaturaLinha).takeIf { _ -> it.TipoBase == 13 } }
                        .mapValues { (_, l) -> l.sumOf { BigDecimal.valueOf(it.Quantidade) } }
                    //Linha fora das retiradas desta ordem (outra fatura, outro tipo de base, sem base): nao e desta ordem.
                    if (porLinha.any { (k, q) -> k == null || k !in limite || acumulado.getValue(k) + q > limite.getValue(k) }) {
                        conflitos += entrega
                        return@forEach
                    }
                    var tentativas = 0
                    while (true) {
                        val leitura = lerAtual(entrega)
                        if (leitura.vinculo == idOrdem) { porLinha.forEach { (k, q) -> acumulado[k!!] = acumulado.getValue(k) + q }; break }
                        if (leitura.vinculo != 0) break
                        if (gravar(entrega, leitura.etag)) {
                            vinculadas += entrega
                            porLinha.forEach { (k, q) -> acumulado[k!!] = acumulado.getValue(k) + q }
                            break
                        }
                        check(++tentativas < 3) { "A entrega $entrega mudou varias vezes durante a sincronizacao; tente de novo." }
                    }
                }
            return vinculadas.sorted() to conflitos.sorted()
        }

        /** Linha do sap-odbc (numeros podem vir como decimal, ex.: 10.0) na mesma forma que o SQLQueries devolvia. */
        private fun inteiro(v: Any?) = v.toString().toDouble().toInt()
        private fun inteiroOuNulo(v: Any?) = v?.toString()?.takeIf { it.isNotBlank() && it != "null" }?.toDouble()?.toInt()

        /** Linha do sap-odbc (inteiro pode vir 10.0 ou texto, decimal como texto) na forma que o SQLQueries devolvia. */
        internal fun notaPedido(l: Map<String, Any?>) = NotaPedido(inteiro(l["DocEntry"]), inteiro(l["PedidoDocEntry"]), inteiro(l["PedidoLinha"]),
            l["Quantidade"].toString().toDouble(), inteiroOuNulo(l["U_faturadoOrdemCarregamento"]), inteiro(l["Tipo"]))

        internal fun linhaEntregaPedido(l: Map<String, Any?>) = LinhaEntregaPedido(inteiro(l["DocEntry"]), l["Quantidade"].toString().toDouble(),
            inteiroOuNulo(l["U_faturadoOrdemCarregamento"]), inteiroOuNulo(l["OrdemPedidoDocEntry"]), inteiroOuNulo(l["OrdemPedidoLinha"]))

        internal fun linhaPedido(l: Map<String, Any?>) = LinhaPedido(inteiro(l["DocEntry"]), inteiro(l["LineNum"]), l["Quantity"].toString().toDouble(),
            inteiroOuNulo(l["DocNum"]), l["LineStatus"]?.toString() ?: "O", l["ItemCode"]?.toString(), l["WhsCode"]?.toString(),
            l["CardCode"]?.toString(), l["CardName"]?.toString(), DocStatus = l["DocStatus"]?.toString().orEmpty())

        internal fun entregaCandidata(linha: Map<String, Any?>) = EntregaCandidata(
            DocEntry = linha["DocEntry"].toString().toDouble().toInt(), DocDate = linha["DocDate"].toString(),
            Vinculo = linha["Vinculo"].toString().toDouble().toInt(), TipoBase = linha["TipoBase"].toString().toDouble().toInt(),
            Fatura = linha["Fatura"].toString().toDouble().toInt(), FaturaLinha = linha["FaturaLinha"].toString().toDouble().toInt(),
            Quantidade = linha["Quantidade"].toString().toDouble())

        internal fun chaveLinha(linha: Map<String, Any?>) = linha["DocEntry"].toString() to linha["BaseLine"].toString()

        internal fun decimal(valor: Any?) = BigDecimal(valor?.toString() ?: "0")

        /**
         * Despesas da nota: so o frete do pedido que ainda nao foi cobrado (decisao do usuario de 2026-12-29). A primeira nota leva tudo.
         * Com mais de uma despesa, o ja cobrado abate na ordem delas: o codigo da nota pode ser outro (simples faturamento) e nao serve de par.
         * Devolve copias: o frete inteiro do pedido continua valendo para o desconto dele ([descontoDaNota]).
         *
         * A despesa vai ligada a do pedido: o SAP a fecha quando o frete acaba, reabre se a nota for cancelada e recusa cobrar outra vez,
         * mesmo que alguem fature no SAP depois da nossa leitura. Despesa que ele ja fechou com saldo nao serve de base e vai sem ligacao.
         *
         * Pedido com desconto de cabecalho vai sem ligacao: com ela o SAP ignora o percentual enviado e grava desconto do pedido x bruto da nota /
         * (bruto - desconto - desonerado - PIX), e a nota de um pedido de 522,23 saiu por 499,19, ou por 3.425,73 com PIX (homologacao, 2026-12-29).
         */
        internal fun despesasDaNota(pedido: OrderSales, cobrado: FreteCobrado): MutableList<AdditionalExpenses> {
            var abater = cobrado.valor.max(BigDecimal.ZERO)
            val ligar = descontoDoPedido(pedido).signum() == 0
            return pedido.documentAdditionalExpenses.mapNotNull { despesa ->
                val valor = BigDecimal.valueOf(despesa.LineTotal)
                val abatido = abater.min(valor.max(BigDecimal.ZERO))
                abater -= abatido
                val falta = (valor - abatido).setScale(2, RoundingMode.HALF_UP)
                if (falta.signum() == 0) return@mapNotNull null
                AdditionalExpenses(despesa.expenseCode, falta.toDouble()).also {
                    it.distributionMethod = despesa.distributionMethod
                    it.TaxType = despesa.TaxType
                    it.DistributionRule = despesa.DistributionRule
                    it.DistributionRule2 = despesa.DistributionRule2
                    //O negociado e o liquido do frete majorado pelo desonerado: encolhe junto, porque o erro 88 compara com ele.
                    it.U_frete_negociado = despesa.U_frete_negociado?.let { negociado ->
                        BigDecimal.valueOf(negociado).multiply(falta).divide(valor, 2, RoundingMode.HALF_UP).toDouble()
                    }
                    if (ligar && despesa.Status != "bost_Close" && despesa.LineNum != null) {
                        it.BaseDocType = DocumentTypes.oOrders.value
                        it.BaseDocEntry = pedido.DocEntry?.toIntOrNull()
                        it.BaseDocLine = despesa.LineNum
                    }
                }
            }.toMutableList()
        }

        /**
         * Entrega de venda futura com frete a cobrar e produto aberto fora desta nota. A nota levaria o frete inteiro, e o SAP so aceita o
         * proporcional ao saldo do contrato (SBO_SP_VALIDACAO_VENDA_FUTURA): a recusa desfaria as notas dos outros pedidos da ordem.
         */
        internal fun freteDeVendaFuturaDividido(pedido: OrderSales, linhas: List<DocumentLines>, cobrado: FreteCobrado?): Boolean {
            if ((pedido.U_venda_futura ?: 0) <= 0 || pedido.U_entrega_vf != 1 || cobrado == null) return false
            val daNota = linhas.map { it.LineNum }.toSet()
            return pedido.DocumentLines.any { it.LineStatus != DocumentStatus.bost_Close.typeName && it.LineNum !in daNota } &&
                despesasDaNota(pedido, cobrado).any { it.expenseCode == AdditionalExpenses.CODIGO_FRETE }
        }

        /** O produto aberto fora da nota ja tem documento de destino (ex.: devolvido em parte): o vinculo o pula, ele nunca entra em ordem nenhuma. */
        internal fun temProdutoSoNoSap(pedido: OrderSales, linhas: List<DocumentLines>, comDestino: Set<Pair<Int, Int>>): Boolean {
            val daNota = linhas.map { it.LineNum }.toSet()
            return pedido.DocumentLines.any { it.LineStatus != DocumentStatus.bost_Close.typeName && it.LineNum !in daNota && (it.DocEntry!! to it.LineNum!!) in comDestino }
        }

        /**
         * [comNotas] = a ordem ja tem (ou acabou de ganhar) nota e nao pode mais ser editada: so resta faturar no SAP e importar.
         * [soNoSap] = os que tem produto que nao entra mais em ordem ([temProdutoSoNoSap]): juntar tudo em uma ordem e impossivel.
         */
        internal fun avisoFreteDividido(pedidos: List<OrderSales>, comNotas: Boolean, geradas: Boolean, soNoSap: List<OrderSales> = emptyList()): String {
            val unir = pedidos - soNoSap.toSet()
            fun retire(p: List<OrderSales>) = "Retire " + if (p.size < pedidos.size) nomes(p) else if (p.size == 1) "este pedido" else "estes pedidos"
            val semNotas = listOfNotNull(
                unir.takeIf { it.isNotEmpty() }?.let { "${retire(it)} da ordem e coloque todos os produtos ${if (it.size == 1) "dele" else "de cada um"} em uma única ordem de carregamento." },
                soNoSap.takeIf { it.isNotEmpty() }?.let { "${retire(it)} da ordem e fature ${if (it.size == 1) "o pedido" else "os pedidos"} no SAP, com o frete proporcional: " +
                    "um dos produtos não pode mais entrar em ordem de carregamento." }).joinToString(" ")
            val um = pedidos.size == 1
            return (if (geradas) "As outras notas e entregas da ordem foram geradas. " else "Nenhuma nota foi gerada. ") +
                nomes(pedidos).replaceFirstChar(Char::uppercase) + (if (um) " é" else " são") + " de venda futura e " + (if (um) "tem" else "têm") +
                " produto aberto fora desta ordem de carregamento, e o SAP não aceita o frete inteiro em uma nota parcial. " +
                (if (comNotas) "Fature ${if (um) "este pedido" else "estes pedidos"} no SAP, com o frete proporcional, e use \"Importar notas e entregas do SAP\"."
                else semNotas)
        }

        /**
         * Estima o total da nota parcial antes do PIX, usando os valores gravados nas linhas do pedido e o desconto da propria nota.
         * O DocTotal do pedido so serve para a nota inteira se nenhuma linha reabriu com o imposto zerado: ali o residuo de centavos que ele
         * guarda nao vai na nota. [freteDesonerado] = desonerado do frete sem negociado por linha do pedido ([fretesDesonerados]).
         */
        internal fun totalNotaParaPix(pedido: OrderSales, nota: Document, freteDesonerado: Map<Int, BigDecimal> = emptyMap()): BigDecimal? {
            if (levaTudo(pedido, nota) && pedido.DocumentLines.none(::descontoTrocado)) return pedido.DocTotal?.toBigDecimalOrNull()

            val brutoNota = totalLinhas(nota.DocumentLines) + nota.totalDespesaAdicional()
            // O mesmo percentual que vai na nota (produtos + frete), nunca o do pedido: ver [descontoDaNota].
            val desconto = brutoNota.multiply(decimal(nota.discountPercent)).movePointLeft(2).setScale(2, RoundingMode.HALF_UP)
            val desoneradoDoFrete = nota.documentAdditionalExpenses.filter { it.temFreteNegociado() }
                .sumOf { (BigDecimal.valueOf(it.LineTotal) - decimal(it.U_frete_negociado)).max(BigDecimal.ZERO) }
            return (brutoNota - desconto - desoneradoDe(nota.DocumentLines) - desoneradoDoFrete - desoneradoSemNegociado(pedido, nota, freteDesonerado))
                .setScale(2, RoundingMode.HALF_UP)
        }

        /**
         * O SAP distribui o frete pelo valor das linhas: a aliquota efetiva das linhas da nota, no pedido, vale para o frete que ela leva.
         * Com a mesma aliquota em todas, vale a proporcao do total: a conta por linha multiplicaria o arredondamento de cada uma, e um centavo a
         * mais no PIX faz o SAP recusar a nota.
         */
        private fun desoneradoSemNegociado(pedido: OrderSales, nota: Document, porLinha: Map<Int, BigDecimal>): BigDecimal {
            fun frete(d: Document) = d.documentAdditionalExpenses.filter { !it.temFreteNegociado() }.sumOf { BigDecimal.valueOf(it.LineTotal) }
            val desonerado = nota.DocumentLines.sumOf { porLinha[it.LineNum] ?: BigDecimal.ZERO }
            val (fretePedido, linhasNota, linhasPedido) = Triple(frete(pedido), totalLinhas(nota.DocumentLines), totalLinhas(pedido.DocumentLines))
            if (desonerado.signum() == 0 || fretePedido.signum() <= 0 || linhasNota.signum() <= 0) return BigDecimal.ZERO
            val pelasLinhas = (desonerado * frete(nota) * linhasPedido).divide(fretePedido * linhasNota, 6, RoundingMode.HALF_UP)
            val peloTotal = (porLinha.values.sumOf { it } * frete(nota)).divide(fretePedido, 6, RoundingMode.HALF_UP)
            val arredondamento = BigDecimal("0.01") * linhasPedido.divide(linhasNota, 6, RoundingMode.HALF_UP)
            return (if ((pelasLinhas - peloTotal).abs() <= arredondamento) peloTotal else pelasLinhas).setScale(2, RoundingMode.HALF_UP)
        }

        /** A folga de arredondamento da trava 88 do SAP (Tolerancia_Arredondamento_Desonerado). */
        private fun toleranciaDoTotal(nota: Document) = BigDecimal("0.05") + BigDecimal("0.02") * nota.DocumentLines.size.toBigDecimal() +
            BigDecimal("0.0001") * nota.DocumentLines.sumOf { decimal(it.Quantity) }

        /**
         * O total que o SAP calculou para a nota ([doSap]) nao e o que o pedido da ([esperado])? Com [limitadoAoPix], [doSap] e o menor entre o
         * total e o saldo dos PIX, e so da para comparar ate esse saldo.
         */
        internal fun totalInesperado(esperado: BigDecimal, doSap: BigDecimal, pix: List<PixPagoDoPedido>, nota: Document, limitadoAoPix: Boolean): Boolean {
            val comparavel = if (limitadoAoPix) esperado.min(pix.sumOf { it.saldo }) else esperado
            return (comparavel - doSap).abs() > toleranciaDoTotal(nota)
        }

        internal fun avisoTotalInesperado(pedido: String, esperado: BigDecimal, doSap: BigDecimal): String {
            fun reais(v: BigDecimal) = "R$ " + v.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',')
            return "$pedido: o SAP calculou outro total para a nota (${reais(doSap)}; o esperado era ${reais(esperado)}). " +
                "Procure a Tecnologia e informe o número do pedido."
        }

        /** O SAP recusou o lote inteiro: diz que nada saiu, porque a recusa so fala de um dos [documentos]. */
        internal fun comNadaGerado(mensagem: String, documentos: Int): String =
            if (mensagem.contains("Nenhuma nota")) mensagem
            else mensagem.trimEnd().removeSuffix(".") + ". Nenhuma nota foi gerada" +
                (if (documentos > 1) ", nem a dos outros pedidos desta ordem." else ".")

        /** Consome os PIX na ordem da consulta (DocNum crescente), ate o total da nota. */
        internal fun abatimentosDoPix(pixPagos: List<PixPagoDoPedido>, totalNota: BigDecimal): List<DownPaymentsToDraw> {
            var restante = totalNota.setScale(2, RoundingMode.DOWN)
            val abatimentos = mutableListOf<DownPaymentsToDraw>()
            for (pix in pixPagos) {
                if (restante.signum() <= 0) break
                val valor = pix.saldo.setScale(2, RoundingMode.DOWN).min(restante)
                if (valor.signum() <= 0) continue
                abatimentos += DownPaymentsToDraw().also {
                    it.docEntry = pix.docEntry
                    it.grossAmountToDraw = valor
                }
                restante -= valor
            }
            return abatimentos
        }

        private val VALOR_DA_TRAVA = Regex(
            """(?:\(7\)\s+)?Pedido com PIX pago: a nota tem que usar o adiantamento ([0-9]+), no total de R\$ ([0-9]+,[0-9]{2}) \(o menor entre o saldo dos PIX do pedido e o total da nota\)\.""",
        )
        /** Texto da trava que esta em producao ate a FINANCEIRA nova ser instalada. */
        private val VALOR_DA_TRAVA_ANTIGA = Regex(
            """(?:\(7\)\s+)?Pedido com PIX pago: use o adiantamento ([0-9]+) \(saldo disponível R\$ [0-9]*,[0-9]{2}\) até zerar a nota ou o adiantamento\. Valor ainda a receber: R\$ ([0-9]*,[0-9]{2})\.""",
        )
        private const val GERAR_DE_NOVO = " Nenhuma nota foi gerada: gere as notas novamente. Se a recusa se repetir, procure o financeiro."
        private val ADIANTAMENTO_DA_TRAVA = Regex("(?:usar|use) o adiantamento (\\d+)")
        private val PEDIDO_DO_PREFIXO = Regex("^Pedido \\S+: ", RegexOption.MULTILINE)

        /** Numero do adiantamento e valor total exigido pela SBO_SP_VALIDACAO_FINANCEIRA. */
        internal fun valorExigidoPeloPix(mensagem: String): Pair<Int, BigDecimal>? = adiantamentoEValor(VALOR_DA_TRAVA, mensagem)

        /**
         * Trava antiga: numero do adiantamento e quanto a nota ainda tinha a receber, JA descontado o que ela abateu.
         * O saldo que o texto cita e so a sobra desse adiantamento, entao nenhum dos dois valores e o total a abater.
         */
        internal fun faltaReceberComPix(mensagem: String): Pair<Int, BigDecimal>? = adiantamentoEValor(VALOR_DA_TRAVA_ANTIGA, mensagem)

        private fun adiantamentoEValor(trava: Regex, mensagem: String): Pair<Int, BigDecimal>? {
            val (adiantamento, valor) = trava.matchEntire(mensagem.trim())?.destructured ?: return null
            return (adiantamento.toIntOrNull() ?: return null) to valor.replace(',', '.').toBigDecimal()
        }

        /** O DocNum que a trava cita pode se repetir entre series. */
        internal fun localizarPix(adiantamento: Int, pixPagos: Map<Int, List<PixPagoDoPedido>>): Pair<Int, Int>? =
            pixPagos.flatMap { (pedido, pix) -> pix.filter { it.docNum == adiantamento }.map { pedido to it.docEntry } }.singleOrNull()

        /**
         * Erro da trava de PIX pago com o pedido certo. O prefixo "Pedido X:" vem da posicao que o SAP devolve
         * no lote e, com varias notas num changeset so, ja apontou um pedido sem PIX. A trava cita o numero do
         * adiantamento, que e o dono verdadeiro: troca o prefixo por ele, ou tira o prefixo se nao achar o dono.
         * O PIX pode ter sido baixado depois da leitura dos saldos: gerar de novo le os saldos atuais.
         * Outro erro volta como veio.
         */
        internal fun comPedidoDoPix(mensagem: String, pixPagos: Map<Int, List<PixPagoDoPedido>>, descricaoDoPedido: Map<Int, String>): String {
            val adiantamento = ADIANTAMENTO_DA_TRAVA.find(mensagem)?.groupValues?.get(1)?.toIntOrNull() ?: return mensagem
            val semPrefixo = mensagem.replace(PEDIDO_DO_PREFIXO, "").trimEnd() + GERAR_DE_NOVO
            val pedido = localizarPix(adiantamento, pixPagos)?.first
            val descricao = pedido?.let { descricaoDoPedido[it] } ?: return semPrefixo
            return "$descricao: $semPrefixo"
        }

        /** Saldo de cada linha de fatura: OpenQty menos o que ordens Abertas ja reservaram. */
        internal fun comSaldo(linhas: List<Map<String, Any?>>): List<Pair<Map<String, Any?>, BigDecimal>> =
            linhas.groupBy { chaveLinha(it) }.values.map { daLinha ->
                val reservado = daLinha.filter { it["OrdemAberta"] != null }.sumOf { decimal(it["Retirada"]) }
                daLinha.first() to decimal(daLinha.first()["OpenQty"]).minus(reservado)
            }

        /** NF de venda futura antiga vem sem localidade: mostra a cidade/UF do endereco de entrega. */
        internal fun localidade(linha: Map<String, Any?>): String? =
            linha["Name"]?.toString()?.takeIf { it.isNotBlank() }
                ?: listOf(linha["CityS"], linha["StateS"]).mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                    .joinToString(" - ").takeIf { it.isNotEmpty() }

        /** Filtro de cidade da busca: contem, sem acento e sem caixa. Sem filtro passa tudo. */
        internal fun cidadeConfere(cidade: String?, filtro: String?): Boolean =
            filtro.isNullOrBlank() || semAcento(cidade).contains(semAcento(filtro))

        /**
         * Filtro de localidade da busca: um ou varios codigos separados por virgula (a tela manda
         * localidade=5,7 ou localidade=5&localidade=7, que o Spring junta com virgula). Vazio = todas.
         * No SQL, o primeiro vira o LIKE de antes (um codigo so se comporta como igualdade, e "%" continua valendo)
         * e a lista inteira vai no IN.
         */
        internal fun localidadesDoFiltro(filtro: String?): List<String> =
            filtro.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .let { if ("%" in it) listOf("%") else it }

        internal fun parametrosFaturas(dataInicial: String, dataFinal: String, filial: Int, localidade: String, vendedor: Int?) =
            parametrosPedidos(dataInicial, dataFinal, filial, localidade, vendedor, null, 0, 0, emptyList(), emptyList())
                .filterKeys { it in setOf("startDate", "finalDate", "localidade", "localidades", "filial", "vendedor", "vendedorDisable") }

        internal fun parametrosPedidos(dataInicial: String, dataFinal: String, filial: Int, localidade: String, vendedor: Int?,
                                       cidade: String?, pagina: Int, porPagina: Int, utilizacoes: List<Int>, sinaisFrete: List<Int>) = mapOf(
            "startDate" to dataInicial,
            "finalDate" to dataFinal,
            "localidade" to (localidadesDoFiltro(localidade).firstOrNull() ?: "%"),
            "localidades" to localidadesDoFiltro(localidade).ifEmpty { listOf("") },
            "cidade" to "%${semAcento(cidade).uppercase()}%",
            "filial" to filial,
            "vendedor" to (vendedor ?: -2),
            "vendedorDisable" to (if (vendedor == null) -2 else Int.MAX_VALUE),
            "inicio" to Math.multiplyExact(pagina, porPagina),
            "fim" to Math.multiplyExact(Math.addExact(pagina, 1), porPagina),
            "utilizacoes" to utilizacoes,
            "sinaisFrete" to sinaisFrete,
        )

        /**
         * Filtro de frete: sinais de TotalExpns aceitos; valor desconhecido = null.
         * Vazio = [semValor]: "com" na busca do carregamento (regra antiga, front sem o parametro), "todos" no painel.
         */
        fun sinaisFrete(frete: String?, semValor: String = "com"): List<Int>? = when (frete?.trim().orEmpty().ifEmpty { semValor }) {
            "com" -> listOf(1)
            "sem" -> listOf(0)
            "todos" -> listOf(-1, 0, 1)
            else -> null
        }

        internal fun semAcento(texto: String?) =
            Normalizer.normalize(texto ?: "", Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").lowercase()

        /** Peso da retirada: a view traz o peso (PesoLinha) e a quantidade (QtdFatura) da linha inteira. */
        internal fun peso(linha: Map<String, Any?>, quantidade: BigDecimal): BigDecimal =
            decimal(linha["PesoLinha"]).multiply(quantidade).divide(decimal(linha["QtdFatura"]), 4, RoundingMode.HALF_UP)
    }
}

/** Frete que as notas ativas do pedido ja cobraram, menos o devolvido. [misturado] = ha nota ou devolucao com frete de mais de um pedido. */
data class FreteCobrado(val valor: BigDecimal, val misturado: Boolean = false)

/** Adiantamento de PIX pago de um pedido: saldo ainda sem abater em nota. */
data class PixPagoDoPedido(val docEntry: Int, val docNum: Int, val saldo: BigDecimal)


@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
class NotaPedido(val DocEntry: Int, val PedidoDocEntry: Int, val PedidoLinha: Int, val Quantidade: Double = 0.0,
                 val U_faturadoOrdemCarregamento: Int? = null, val Tipo: Int = 13, val NaOrdem: Int = 1)

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
class LinhaPedido(val DocEntry: Int, val LineNum: Int, val Quantity: Double = 0.0, val DocNum: Int? = null, val LineStatus: String = "O",
                  val ItemCode: String? = null, val WhsCode: String? = null, val CardCode: String? = null, val CardName: String? = null,
                  val DocStatus: String = "O")

/**
 * Linha de entrega (ODLN ativa) de entrega com linha baseada em pedido desta ordem. OrdemPedido* vem nulo quando a linha
 * da entrega nao e de linha de pedido desta ordem (sem CASE no SQL: a view so devolve as colunas, o resto sai aqui).
 */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
class LinhaEntregaPedido(val DocEntry: Int, val Quantidade: Double = 0.0, val U_faturadoOrdemCarregamento: Int? = null,
                         val OrdemPedidoDocEntry: Int? = null, val OrdemPedidoLinha: Int? = null) {
    fun comoNotaPedido() = NotaPedido(DocEntry, OrdemPedidoDocEntry ?: -1, OrdemPedidoLinha ?: -1, Quantidade,
        U_faturadoOrdemCarregamento, 15, if (OrdemPedidoDocEntry == null) 0 else 1)
}

/** aGerar: linhas (pedido, linha) abertas e sem nenhuma cobertura; importar/bloqueados: DocNums que impedem gerar. */
class PlanoDeGeracao(val aGerar: Set<Pair<Int, Int>>, val importar: List<String>, val bloqueados: List<String>,
                     val linhasAGerar: List<LinhaPedido> = emptyList(), val pedidosPendentes: Set<Int> = emptySet()) {
    fun recusa(): String? = when {
        importar.isNotEmpty() -> "Pedido(s) ${importar.joinToString()} já têm nota ou entrega no SAP. Use \"Importar notas e entregas do SAP\" antes de gerar."
        bloqueados.isNotEmpty() -> "Pedido(s) ${bloqueados.joinToString()} têm linha sem nota completa que a ordem não consegue gerar. Nada foi gerado; confira a aba Notas Emitidas."
        else -> null
    }
}

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
class EntregaRetirada(val DocEntry: Int, val Fatura: Int, val FaturaLinha: Int, val Quantidade: Double = 0.0)

/** Linha de entrega (ODLN ativa; TipoBase/Fatura/FaturaLinha = -1 sem base) de entrega que tem alguma linha de retirada da ordem; Vinculo = U_faturadoOrdemCarregamento (0 = livre). */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
class EntregaCandidata(val DocEntry: Int, val DocDate: String, val Vinculo: Int = 0, val TipoBase: Int = 13, val Fatura: Int,
                       val FaturaLinha: Int, val Quantidade: Double = 0.0)

/** Outro usuario/instancia mudou a ordem entre a leitura e a gravacao (SAP respondeu 412). */
class ConflitoDeVersaoException : RuntimeException("A ordem foi alterada por outro usuário, recarregue.")

/** A situacao da ordem nao permite cancelar. */
class CancelamentoRecusadoException(mensagem: String) : RuntimeException(mensagem)

/** motivo = por que nao pode fechar (null = pode); etag = da leitura, para o PATCH condicional do fechamento. */
class ValidacaoFechamento(val motivo: String?, val etag: String?)

/** Vinculo atual da NF (U_faturadoOrdemCarregamento) e o ETag da leitura, para o PATCH condicional. */
class LeituraNota(val vinculo: Int, val etag: String?)

/**
 * vinculadas: notas gravadas agora; jaVinculadas: ja estavam na ordem; conflitos: ligadas a outra ordem;
 * pedidosSemNota: pedidos com linha ainda nao faturada por inteiro; faturasReservaPendentes: retiradas de NF de
 * venda futura da ordem que ainda nao cobertas por entrega; entregasVinculadas: entregas (ODLN) ligadas agora a esta
 * ordem; entregasConflito: entregas candidatas nao ligadas porque estourariam a quantidade retirada. Entregas ja ligadas
 * a esta ordem nao aparecem em jaVinculadas (que e so de NF).
 */
class SincronizacaoNotas(val vinculadas: List<Int>, val jaVinculadas: List<Int>, val conflitos: List<Int>,
                         val pedidosSemNota: List<Int>, val faturasReservaPendentes: Int = 0,
                         val entregasVinculadas: List<Int> = emptyList(), val entregasConflito: List<Int> = emptyList()) {
    val todosFaturados get() = pedidosSemNota.isEmpty() && faturasReservaPendentes == 0

    fun comEntregas(vinculadas: List<Int>, conflito: List<Int>) =
        SincronizacaoNotas(this.vinculadas, jaVinculadas, conflitos, pedidosSemNota, faturasReservaPendentes, vinculadas, conflito)
}
