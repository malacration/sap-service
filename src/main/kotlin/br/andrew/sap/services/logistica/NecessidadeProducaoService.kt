package br.andrew.sap.services.logistica

import br.andrew.sap.model.logistica.DepositoNecessidade
import br.andrew.sap.model.logistica.DetalheNecessidade
import br.andrew.sap.model.logistica.DocumentoNecessidade
import br.andrew.sap.model.logistica.NecessidadeProducao
import br.andrew.sap.model.logistica.NecessidadeProducaoDetalhe
import br.andrew.sap.model.logistica.NecessidadeProducaoLinha
import br.andrew.sap.model.logistica.TipoDocumentoNecessidade
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Necessidade de producao: estoque, pedido, contrato, sem previsao, em producao e em carregamento, por produto.
 *
 * Dois recortes independentes, sempre recalculados aqui a partir do que o usuario marcou:
 *  - depositos: de onde sai o Estoque. So os da faixa de produtos, fora os excluidos por configuracao.
 *  - filiais: de onde sai a venda - Pedido e Sem previsao (contrato e nota de simples faturamento),
 *    cada documento pela propria filial.
 * Marcar uma filial nao limita os depositos: da para ver a venda de uma filial contra o estoque da
 * fabrica mais o da filial.
 */
@Service
class NecessidadeProducaoService(
    private val odbc: OdbcClient,
    /**
     * Depositos que nunca entram na conta (refugo, descarte, nao conformidade). Lista separada por
     * virgula; variavel de ambiente NECESSIDADE_PRODUCAO_DEPOSITOS_EXCLUIDOS.
     */
    @Value("\${necessidade-producao.depositos-excluidos:\${NECESSIDADE_PRODUCAO_DEPOSITOS_EXCLUIDOS:}}")
    depositosExcluidos: List<String> = listOf(),
    /**
     * Utilizacoes de simples faturamento (OUSG.ID). O pedido delas sai da coluna Pedido e o que falta
     * entregar das notas delas entra em Sem previsao. Variavel NECESSIDADE_PRODUCAO_UTILIZACOES_SIMPLES_FATURAMENTO.
     */
    @Value("\${necessidade-producao.utilizacoes-simples-faturamento:\${NECESSIDADE_PRODUCAO_UTILIZACOES_SIMPLES_FATURAMENTO:16}}")
    utilizacoesSimplesFaturamento: List<Int> = listOf(16),
    private val relogio: Clock = Clock.systemUTC(),
) {
    private val depositosExcluidos = depositosExcluidos.map { it.trim() }.filter { it.isNotEmpty() }
    private val utilizacoes = utilizacoesSimplesFaturamento

    private val sqlDepositos by lazy { SqlResource.carregar("odbc/necessidade-producao-depositos.sql") }
    private val sqlNecessidadeCompleta by lazy { SqlResource.carregar("odbc/necessidade-producao.sql") }
    private val variantes = java.util.concurrent.ConcurrentHashMap<Carregamento, String>()
    private val sqlCarregamentoMetadados by lazy { SqlResource.carregar("odbc/necessidade-producao-carregamento-metadados.sql") }

    private val log = LoggerFactory.getLogger(NecessidadeProducaoService::class.java)

    /** O que o banco tem para Em carregamento: a parte dos pedidos e a das retiradas de nota sao independentes. */
    private data class Carregamento(val pedido: Boolean, val nota: Boolean)
    private class Verificado(val carregamento: Carregamento, val em: Instant, val falha: Boolean = false)

    @Volatile private var verificado: Verificado? = null
    private val sondagem = Any()

    /**
     * Em carregamento depende de tabelas e campos de usuario que nem todo banco tem, e que podem existir mesmo com
     * fields.carregamento desligado (a flag so decide a criacao no boot). Pergunta ao dicionario do SAP, uma parte
     * por vez. Completo ("sim" nas duas) vale ate reiniciar; com falta, e perguntado de novo depois de [RECHECAGEM]
     * (alguem pode provisionar), e a falha e lembrada por [BACKOFF_FALHA]. Uma sondagem por vez e a conferencia do cache dentro do bloqueio: uma resposta
     * antiga nunca sobrescreve uma mais nova.
     * Se a pergunta falhar nao se conclui nada: vale a resposta anterior ou, sem ela, tudo disponivel - o SQL completo, que
     * o relatorio sempre rodou e que erra visivelmente num banco sem as tabelas em vez de mostrar zero escondido.
     */
    private fun carregamento(): Carregamento {
        valido(verificado)?.let { return it }
        synchronized(sondagem) {
            val anterior = verificado
            valido(anterior)?.let { return it }
            return try {
                val linha = odbc.consultar(sqlCarregamentoMetadados, mapOf(), 1).rows.first()
                val novo = Carregamento(decimal(linha["Pedido"]).toInt() == 1, decimal(linha["Nota"]).toInt() == 1)
                verificado = Verificado(novo, relogio.instant())
                novo
            } catch (e: Exception) {
                log.warn("Nao foi possivel verificar as tabelas de carregamento, valendo a ultima resposta: {}", e.message)
                // A falha tambem vale por [BACKOFF_FALHA]: quem estava na fila do bloqueio nao repete o timeout.
                val assumido = anterior?.carregamento ?: COMPLETO
                verificado = Verificado(assumido, relogio.instant(), falha = true)
                assumido
            }
        }
    }

    private fun valido(v: Verificado?): Carregamento? = v?.takeIf {
        when {
            it.falha -> Duration.between(it.em, relogio.instant()) < BACKOFF_FALHA
            else -> it.carregamento == COMPLETO || Duration.between(it.em, relogio.instant()) < RECHECAGEM
        }
    }?.carregamento

    private fun sqlNecessidade(): String {
        val c = carregamento()
        return if (c == COMPLETO) sqlNecessidadeCompleta
        else variantes.getOrPut(c) { semCarregamento(sqlNecessidadeCompleta, c.pedido, c.nota) }
    }
    private val sqlPedidos by lazy { SqlResource.carregar("odbc/necessidade-producao-pedidos.sql") }
    private val sqlSemPrevisao by lazy { SqlResource.carregar("odbc/necessidade-producao-sem-previsao.sql") }
    private val sqlEmProducao by lazy { SqlResource.carregar("odbc/necessidade-producao-em-producao.sql") }
    private val sqlEmCarregamentoPedido by lazy { SqlResource.carregar("odbc/necessidade-producao-em-carregamento-pedido.sql") }
    private val sqlEmCarregamentoNota by lazy { SqlResource.carregar("odbc/necessidade-producao-em-carregamento-nota.sql") }

    fun depositos(itemDe: String, itemAte: String): List<DepositoNecessidade> {
        val faixa = faixa(itemDe, itemAte)
        return odbc.consultar(sqlDepositos, mapOf("itemDe" to faixa.first, "itemAte" to faixa.second), MAX_DEPOSITOS)
            .rows
            .map {
                DepositoNecessidade(
                    whsCode = it["WhsCode"].toString(),
                    whsName = it["WhsName"]?.toString() ?: "",
                    filial = decimal(it["BPLId"]).toInt(),
                    filialNome = it["BPLName"]?.toString(),
                    estoque = decimal(it["Estoque"]),
                )
            }
            .filter { it.whsCode !in depositosExcluidos }
    }

    /**
     * @param depositos vazio = todos os depositos da faixa (fora os excluidos)
     * @param filiais vazio = todas as filiais dos depositos da faixa
     */
    fun consultar(itemDe: String, itemAte: String, filiais: List<Int>, depositos: List<String>): NecessidadeProducao {
        val faixa = faixa(itemDe, itemAte)
        val recorte = recorte(faixa, filiais, depositos)
        val params = mapOf(
            "itemDe" to faixa.first,
            "itemAte" to faixa.second,
            "depositos" to recorte.depositos,
            "filiais" to recorte.filiais,
            "utilizacoes" to utilizacoesParaIn(),
        )
        val linhas = odbc.consultar(sqlNecessidade(), params, MAX_PRODUTOS).rows.map {
            NecessidadeProducaoLinha(
                itemCode = it["ItemCode"].toString(),
                itemName = it["ItemName"]?.toString() ?: "",
                grupo = it["Grupo"]?.toString(),
                linha = it["Linha"]?.toString()?.takeIf { valor -> valor.isNotBlank() },
                linhaNome = it["LinhaNome"]?.toString(),
                linhaOrdem = it["LinhaOrdem"]?.let { valor -> decimal(valor).toInt() },
                unidade = it["Unidade"]?.toString(),
                estoque = decimal(it["Estoque"]),
                pedido = decimal(it["Pedido"]),
                contratoVendaFutura = decimal(it["ContratoVendaFutura"]),
                semPrevisao = decimal(it["SimplesFaturamento"]),
                emProducao = decimal(it["EmProducao"]),
                emCarregamento = decimal(it["EmCarregamento"]),
            )
        }
        return NecessidadeProducao(
            linhas = linhas.sortedWith(compareBy({ it.saldoParaPedido }, { it.itemCode })),
            depositos = recorte.depositos,
            filiais = recorte.filiais,
            depositosExcluidos = depositosExcluidos,
            utilizacoesSimplesFaturamento = utilizacoes,
        )
    }

    /**
     * Documentos por tras de uma celula. O recorte e o mesmo do relatorio, refeito para o produto,
     * entao a soma dos saldos fecha com a celula clicada.
     *  - PEDIDO, EM_CARREGAMENTO: venda das filiais; CONTRATO e SEM_PREVISAO: as duas metades do
     *    mesmo SQL (contrato de venda futura x nota de simples faturamento).
     *  - EM_PRODUCAO: ordens de producao dos depositos (vazio = todos os da faixa, fora os excluidos).
     */
    fun detalhe(
        itemCode: String,
        detalhe: DetalheNecessidade,
        filiais: List<Int>,
        depositos: List<String> = listOf(),
        itemDe: String? = null,
        itemAte: String? = null,
    ): NecessidadeProducaoDetalhe {
        val item = faixa(itemCode, itemCode).first
        if (detalhe == DetalheNecessidade.EM_PRODUCAO) return emProducao(item, filiais, depositos)
        val filiaisEfetivas = filiaisDoDetalhe(item, itemDe, itemAte, filiais)
        if (detalhe == DetalheNecessidade.EM_CARREGAMENTO) return emCarregamento(item, filiaisEfetivas)
        val tipoDaColuna = when (detalhe) {
            DetalheNecessidade.CONTRATO -> TipoDocumentoNecessidade.VENDA_FUTURA
            DetalheNecessidade.SEM_PREVISAO -> TipoDocumentoNecessidade.SIMPLES_FATURAMENTO
            else -> null
        }
        val params = mapOf(
            "itemCode" to item,
            "filiais" to filiaisEfetivas,
            "utilizacoes" to utilizacoesParaIn(),
        ) + (tipoDaColuna?.let { mapOf("tipo" to it.name) } ?: mapOf())
        val sql = when (detalhe) {
            DetalheNecessidade.PEDIDO -> sqlPedidos
            DetalheNecessidade.CONTRATO, DetalheNecessidade.SEM_PREVISAO -> sqlSemPrevisao
            DetalheNecessidade.EM_CARREGAMENTO, DetalheNecessidade.EM_PRODUCAO -> error("tratado acima")
        }
        val documentos = odbc.consultar(sql, params, MAX_DOCUMENTOS).rows.map { documento(it) }
        return NecessidadeProducaoDetalhe(item, detalhe, documentos, filiaisEfetivas)
    }

    /**
     * Filiais da venda no detalhe. Com a faixa da consulta (itemDe E itemAte, e o produto dentro dela) a conta e a do
     * relatorio - filiais pedidas validadas contra as dos depositos da faixa toda, nenhuma pedida = todas -, e o
     * documento de uma filial sem deposito do produto clicado, mas somado na celula, nao se perde. Sem a faixa, o
     * recorte e o dos depositos elegiveis do proprio produto.
     */
    private fun filiaisDoDetalhe(item: String, itemDe: String?, itemAte: String?, filiais: List<Int>): List<Int> {
        if (itemDe == null && itemAte == null) return filiais(depositos(item, item), filiais)
        if (itemDe == null || itemAte == null)
            throw NecessidadeProducaoException("Informe o produto inicial e o final da faixa, ou nenhum dos dois.")
        val faixa = faixa(itemDe, itemAte)
        if (item < faixa.first || item > faixa.second)
            throw NecessidadeProducaoException("O produto $item esta fora da faixa informada.")
        // Item dentro dos limites mas fora do relatorio (inativo, sem deposito elegivel) nao ganha documentos pelas filiais dos outros.
        filiais(depositos(item, item), listOf())
        return filiais(depositos(faixa.first, faixa.second), filiais)
    }

    /** So as partes que o banco tem; sem nenhuma, vazio e sem consulta. */
    private fun emCarregamento(item: String, filiaisEfetivas: List<Int>): NecessidadeProducaoDetalhe {
        val tem = carregamento()
        val params = mapOf("itemCode" to item, "filiais" to filiaisEfetivas, "utilizacoes" to utilizacoesParaIn())
        val documentos = listOfNotNull(
            sqlEmCarregamentoPedido.takeIf { tem.pedido },
            sqlEmCarregamentoNota.takeIf { tem.nota },
        ).flatMap { sql -> odbc.consultar(sql, params, MAX_DOCUMENTOS).rows.map { documento(it) } }
            .sortedWith(compareBy({ it.previsao ?: "" }, { it.docNum }))
        return NecessidadeProducaoDetalhe(item, DetalheNecessidade.EM_CARREGAMENTO, documentos, filiaisEfetivas)
    }

    /** Ordens de producao dependem so do deposito: a filial da venda nao entra, nem a recusa por filial sem venda. */
    private fun emProducao(item: String, filiais: List<Int>, depositos: List<String>): NecessidadeProducaoDetalhe {
        val possiveis = depositos(item, item)
        val efetivos = possiveis.filter { depositos.isEmpty() || it.whsCode in depositos }.map { it.whsCode }
        if (efetivos.isEmpty())
            throw NecessidadeProducaoException("Nenhum deposito selecionado tem os produtos da faixa informada.")
        val documentos = odbc.consultar(sqlEmProducao, mapOf("itemCode" to item, "depositos" to efetivos), MAX_DOCUMENTOS)
            .rows.map { documento(it) }
        val filiaisDosDepositos = possiveis.map { it.filial }.filter { it != 0 }.distinct().sorted()
            .filter { filiais.isEmpty() || it in filiais }
        return NecessidadeProducaoDetalhe(item, DetalheNecessidade.EM_PRODUCAO, documentos, filiaisDosDepositos)
    }

    private class Recorte(val depositos: List<String>, val filiais: List<Int>)

    private fun recorte(faixa: Pair<String, String>, filiais: List<Int>, depositos: List<String>): Recorte {
        val possiveis = depositos(faixa.first, faixa.second)
        val efetivos = possiveis.filter { depositos.isEmpty() || it.whsCode in depositos }.map { it.whsCode }
        if (efetivos.isEmpty())
            throw NecessidadeProducaoException("Nenhum deposito selecionado tem os produtos da faixa informada.")
        return Recorte(efetivos, filiais(possiveis, filiais))
    }

    /** Filiais da venda: as pedidas que existem nos depositos da faixa; nenhuma pedida = todas. */
    private fun filiais(possiveis: List<DepositoNecessidade>, filiais: List<Int>): List<Int> {
        // Filial 0 e deposito sem filial: nenhum documento de venda e lancado nela.
        val conhecidas = possiveis.map { it.filial }.filter { it != 0 }.distinct().sorted()
        val efetivas = if (filiais.isEmpty()) conhecidas else conhecidas.filter { it in filiais }
        if (efetivas.isEmpty())
            throw NecessidadeProducaoException("Nenhuma filial selecionada vende os produtos da faixa informada.")
        return efetivas
    }

    // IN () vazio e erro de sintaxe; -1 nao e utilizacao nenhuma.
    private fun utilizacoesParaIn() = utilizacoes.ifEmpty { listOf(-1) }

    private fun documento(it: Map<String, Any?>) = DocumentoNecessidade(
        tipo = TipoDocumentoNecessidade.valueOf(it["Tipo"].toString()),
        docEntry = decimal(it["DocEntry"]).toInt(),
        docNum = decimal(it["DocNum"]).toInt(),
        data = it["Data"]?.toString(),
        previsao = it["Previsao"]?.toString(),
        cardCode = it["CardCode"]?.toString(),
        cardName = it["CardName"]?.toString(),
        filial = decimal(it["BPLId"]).toInt(),
        filialNome = it["BPLName"]?.toString(),
        deposito = it["Deposito"]?.toString(),
        vendedor = it["Vendedor"]?.toString(),
        contratoVendaFutura = it["ContratoVendaFutura"]?.let { valor -> decimal(valor).toInt() },
        ordemCarregamento = it["OrdemCarregamento"]?.let { valor -> decimal(valor).toInt() },
        quantidade = decimal(it["Quantidade"]),
        entregue = decimal(it["Entregue"]),
        emPedido = decimal(it["EmPedido"]),
        saldo = decimal(it["Saldo"]),
    )

    private fun faixa(itemDe: String, itemAte: String): Pair<String, String> {
        val de = itemDe.trim().uppercase()
        val ate = itemAte.trim().uppercase()
        if (de.isEmpty() || ate.isEmpty())
            throw NecessidadeProducaoException("Informe o produto inicial e o final da faixa.")
        if (de.length > 50 || ate.length > 50)
            throw NecessidadeProducaoException("Codigo de produto invalido.")
        return if (de <= ate) de to ate else ate to de
    }

    /** O sap-odbc manda BigDecimal como texto; ler como Double perderia casas. */
    private fun decimal(valor: Any?): BigDecimal = when (valor) {
        null -> BigDecimal.ZERO
        is BigDecimal -> valor
        else -> valor.toString().trim().toBigDecimalOrNull()
            ?: throw IllegalStateException("Valor nao numerico vindo da consulta: '$valor'")
    }

    private companion object {
        private val COMPLETO = Carregamento(pedido = true, nota = true)

        /** Troca por conjuntos vazios so as CTEs das partes que o banco nao tem, para o SQL nao tocar no que nao existe. */
        fun semCarregamento(sql: String, pedido: Boolean, nota: Boolean): String {
            val inicioPedido = sql.indexOf("EM_CARREG_PEDIDO AS (")
            val inicioNota = sql.indexOf("RETIRADA_NOTA AS (")
            val fim = sql.indexOf("\nSELECT\n    item.")
            check(inicioPedido in 0 until inicioNota && inicioNota < fim) { "necessidade-producao.sql mudou: ajuste semCarregamento" }
            val vazio = "AS (SELECT CAST(NULL AS NVARCHAR(50)) AS \"ItemCode\", CAST(0 AS DECIMAL(21, 6)) AS \"Qtd\" FROM DUMMY WHERE 1 = 0)"
            val trechoPedido = if (pedido) sql.substring(inicioPedido, inicioNota) else "EM_CARREG_PEDIDO $vazio,\n"
            val trechoNota = if (nota) sql.substring(inicioNota, fim) else "EM_CARREG_NOTA $vazio"
            return sql.substring(0, inicioPedido) + trechoPedido + trechoNota + sql.substring(fim)
        }

        val RECHECAGEM: Duration = Duration.ofMinutes(5)
        val BACKOFF_FALHA: Duration = Duration.ofSeconds(45)
        const val MAX_DEPOSITOS = 1000
        const val MAX_PRODUTOS = 5000
        const val MAX_DOCUMENTOS = 5000
    }
}

class NecessidadeProducaoException(override val message: String) : RuntimeException(message)
