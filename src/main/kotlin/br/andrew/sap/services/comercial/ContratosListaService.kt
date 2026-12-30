package br.andrew.sap.services.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda
import com.fasterxml.jackson.annotation.JsonProperty
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.TimeoutException

/** Filtros de situacao da lista; com mais de um, o contrato precisa atender a todos. Os nomes vao na URL da tela. */
enum class FiltroContrato { desbalanceado, entregaPendente, tituloVencido, problema }

/** O que a tela pediu. -1 = sem filtro, como a tela sempre mandou; [status] nulo = todos; [vendedor] nulo = todos (-1 e um "vendedor" do SAP). */
data class FiltrosContratos(
    val status: Set<Status>? = setOf(Status.aberto), val idContrato: Int = -1, val filial: Int = -1, val cliente: String = "-1",
    val vendedor: Int? = null, val situacoes: Set<FiltroContrato> = emptySet(),
)

/** Os nomes dos campos do contrato sao os do SAP, como no GET do contrato. Sem usuario do portal: a consulta nem o le. */
data class ContratoNaLista(
    @get:JsonProperty("DocEntry") val docEntry: Int,
    @get:JsonProperty("DocNum") val docNum: Int?,
    @get:JsonProperty("Series") val series: String?,
    @get:JsonProperty("U_orderDocEntry") val pedido: Int,
    @get:JsonProperty("OrderDocNum") val numeroPedido: String?,
    @get:JsonProperty("U_cardCode") val cliente: String,
    @get:JsonProperty("U_cardName") val nomeCliente: String?,
    @get:JsonProperty("U_vendedor") val vendedor: Int,
    @get:JsonProperty("SalesEmployeeName") val nomeVendedor: String?,
    @get:JsonProperty("U_filial") val filial: Int,
    @get:JsonProperty("Bplname") val nomeFilial: String?,
    @get:JsonProperty("U_valorFrete") val valorFrete: BigDecimal,
    /** Produtos do contrato pelo preco negociado, sem frete. */
    @get:JsonProperty("U_valorProdutos") val valorProdutos: BigDecimal,
    @get:JsonProperty("U_Localidade") val localidade: Int?,
    @get:JsonProperty("U_RegiaoCode") val regiao: String?,
    @get:JsonProperty("U_condicaoPagamento") val condicaoPagamento: Int?,
    @get:JsonProperty("CondicaoPagamentoNome") val nomeCondicao: String?,
    @get:JsonProperty("U_status") val status: String,
    @get:JsonProperty("U_dataCriacao") val criado: String,
    /** Total das notas de entrega menos as devolucoes, com o frete delas. */
    @get:JsonProperty("Entregue") val entregue: BigDecimal,
    /** O que falta entregar pelo preco negociado, sem frete. Nulo = contrato cancelado, que nao tem o que entregar. */
    @get:JsonProperty("AEntregar") val aEntregar: BigDecimal?,
    @get:JsonProperty("Desbalanceado") val desbalanceado: Boolean,
    @get:JsonProperty("TituloVencido") val tituloVencido: Boolean,
    /** Nulo = nao foi possivel conferir, e nunca quer dizer que nao ha problema. */
    @get:JsonProperty("Problemas") val problemas: List<String>? = null,
)

/** [total] = contratos do filtro inteiro. [nextLink] vazio = acabou. */
data class PaginaContratos(val content: List<ContratoNaLista>, val nextLink: String, val total: Int)

data class VendedorDaLista(val codigo: Int, val nome: String)

/**
 * A lista "Venda Futura", direto do HANA pelo sap-odbc. Quem ve o que: admin tudo; os demais os contratos da propria carteira
 * ([AcessoLeituraDocumentoVenda.vendedorDaCarteira]) e, com papel de filial, os das filiais de leitura do login - o mesmo recorte do
 * detalhe do contrato. Esse recorte vai nos parametros de TODA consulta daqui ([acesso]) e nunca vem da tela nem do link da pagina
 * seguinte; os filtros so estreitam. O SQL dele esta num lugar so: odbc/trecho/contratos-visiveis.sql. A unica excecao e [resumo], de um
 * contrato que o controller ja liberou.
 */
@Service
class ContratosListaService(
    private val odbc: OdbcClient,
    private val pernasSoltas: PernasSoltasContratoService,
    @Value("\${venda-futura.adiantamento-item:}") private val itemApropriacao: String,
) {
    private val logger = LoggerFactory.getLogger(ContratosListaService::class.java)

    private class Posicao(val data: String, val contrato: Int)

    fun primeiraPagina(auth: User, filtros: FiltrosContratos): PaginaContratos = pagina(auth, filtros, null)

    /** O link vai e volta pela tela: dele so se aproveitam os filtros e a posicao, e o recorte e sempre o de quem pede. */
    fun proximaPagina(auth: User, link: String): PaginaContratos {
        fun recusar(): Nothing = throw PedidoRecusadoException("Página inválida; consulte a lista de novo")
        val partes = link.trim().takeIf { it.startsWith(PREFIXO_LINK) }?.removePrefix(PREFIXO_LINK)?.split("&") ?: recusar()
        val valores = partes.associate {
            it.substringBefore("=") to try { URLDecoder.decode(it.substringAfter("=", ""), Charsets.UTF_8) } catch (e: IllegalArgumentException) { recusar() }
        }
        if (valores.size != partes.size || valores.keys != CAMPOS_LINK) recusar()
        fun inteiro(nome: String) = valores.getValue(nome).toIntOrNull() ?: recusar()
        val posicao = valores.getValue("apos").let { apos ->
            val contrato = apos.substringAfter("_", "").toIntOrNull()?.takeIf { it > 0 } ?: recusar()
            Posicao(try { LocalDate.parse(apos.substringBefore("_")).toString() } catch (e: Exception) { recusar() }, contrato)
        }
        val filtros = FiltrosContratos(
            status = try { statusPedidos(valores.getValue("status")) } catch (e: IllegalArgumentException) { recusar() },
            idContrato = inteiro("idContrato"), filial = inteiro("filial"), cliente = valores.getValue("cliente"),
            vendedor = valores.getValue("vendedor").ifEmpty { null }?.let { it.toIntOrNull() ?: recusar() },
            situacoes = valores.getValue("filtros").split(",").filter { it.isNotEmpty() }
                .map { FiltroContrato.entries.firstOrNull { f -> f.name == it } ?: recusar() }.toSet())
        return pagina(auth, filtros, posicao)
    }

    /** Para o filtro: so quem ve mais que a propria carteira escolhe vendedor. */
    fun vendedores(auth: User): List<VendedorDaLista> {
        if (!auth.isAdmin() && !auth.listaContratosDaFilial()) return emptyList()
        return consultar("contratos-lista-vendedores", acesso(auth) + basicos(FiltrosContratos(status = null)), MAX_LINHAS)
            .map { VendedorDaLista(it.inteiro("Codigo"), it["Nome"]?.toString() ?: it["Codigo"].toString()) }
    }

    private fun pagina(auth: User, filtros: FiltrosContratos, posicao: Posicao?): PaginaContratos {
        check(itemApropriacao.isNotBlank()) { "Configure venda-futura.adiantamento-item" }
        val inicio = System.nanoTime()
        val base = acesso(auth) + basicos(filtros)
        val soProblemas = FiltroContrato.problema in filtros.situacoes
        // com o filtro ligado as pernas soltas sao procuradas em todos os contratos dele; desligado, so nos da pagina
        val comProblema = if (!soProblemas) null else
            pernasSoltas.problemas(consultar("contratos-lista-ids", base, MAX_LINHAS).map { it.inteiro("DocEntry") }, SEGUNDOS_CONSULTA)
                .ifEmpty { return PaginaContratos(emptyList(), "", 0) }
        val linhas = linhas(base, filtros.situacoes, comProblema?.keys, posicao)
        val daPagina = linhas.take(PAGINA)
        val problemas = comProblema ?: problemasDaPagina(daPagina.map { it.inteiro("DocEntry") }, inicio)
        val contratos = daPagina.map { contrato(it, problemas) }
        return PaginaContratos(contratos, if (linhas.size > PAGINA) link(filtros, contratos.last()) else "",
            linhas.firstOrNull()?.inteiro("Total") ?: 0)
    }

    /** [comProblema] nulo = sem o filtro de problemas. */
    private fun linhas(base: Map<String, Any>, situacoes: Set<FiltroContrato>, comProblema: Set<Int>?, posicao: Posicao?): List<Map<String, Any?>> {
        fun ligado(filtro: FiltroContrato) = if (filtro in situacoes) 1 else 0
        return consultar("contratos-lista", base + mapOf(
            "hoje" to CarimboPortal.hoje().toString(), "apropriacao" to itemApropriacao,
            "soProblemas" to if (comProblema != null) 1 else 0, "problemas" to (comProblema?.toList() ?: listOf(NENHUM)),
            "soDesbalanceados" to ligado(FiltroContrato.desbalanceado), "soPendentes" to ligado(FiltroContrato.entregaPendente),
            "soVencidos" to ligado(FiltroContrato.tituloVencido),
            "aposContrato" to (posicao?.contrato ?: 0), "aposData" to (posicao?.data ?: "1900-01-01")), PAGINA + 1)
    }

    /**
     * Os valores de um contrato, pela mesma consulta da lista: as duas telas nunca discordam. Sem recorte por login: quem chama ja conferiu
     * o acesso a este contrato (LeituraContratoVendaFutura), e a resposta e igual para todos. Nulo = a lista tambem nao o mostra a ninguem.
     */
    fun resumo(contrato: Int): ResumoContrato? {
        check(itemApropriacao.isNotBlank()) { "Configure venda-futura.adiantamento-item" }
        require(contrato > 0) { "Contrato inválido: $contrato" }
        val semRecorte = mapOf("todos" to 1, "vendedor" to NENHUM, "filiais" to listOf(NENHUM))
        val l = linhas(semRecorte + basicos(FiltrosContratos(idContrato = contrato)), emptySet(), null, null).firstOrNull() ?: return null
        check(l.inteiro("DocEntry") == contrato) { "Resumo do contrato $contrato: veio o ${l["DocEntry"]}" }
        // valor que nao veio nunca vira zero no resumo
        fun valor(campo: String) = requireNotNull(l[campo]) { "Resumo do contrato $contrato sem $campo" }.toString().toBigDecimal()
        return ResumoContrato.de(contrato, l["U_status"].toString(), valor("TotalContrato"), l.decimal("U_valorFrete"), valor("Entregue"),
            l["AEntregar"]?.let { valor("AEntregar") }, l["FreteAEntregar"]?.let { valor("FreteAEntregar") }, valor("Adiantamentos"),
            valor("Recebido"), valor("Diferenca"), l.inteiro("Desbalanceado") == 1)
    }

    /**
     * Aqui o problema e so um aviso na linha: se falhar ou demorar, a lista abre do mesmo jeito e a tela diz que nao conferiu. O
     * [prazoProblemas] conta do [inicio] da pagina, para a resposta inteira caber no prazo da tela. Quando a propria pagina ja passou
     * dele, a tela vai pedir de novo de qualquer forma (LeiturasContratoNoPrazo): a conferencia ganha um prazo inteiro.
     */
    private fun problemasDaPagina(contratos: List<Int>, inicio: Long): Map<Int, List<String>>? {
        if (contratos.isEmpty()) return emptyMap()
        val resta = prazoProblemas - Duration.ofNanos(System.nanoTime() - inicio)
        return try {
            Leitura { pernasSoltas.problemas(contratos, SEGUNDOS_AVISO) }.ler(if (resta > Duration.ZERO) resta else prazoProblemas)
        } catch (e: TimeoutException) {
            logger.warn("Lista de contratos: pernas soltas nao conferidas a tempo")
            null
        } catch (e: Exception) {
            logger.error("Lista de contratos: pernas soltas nao conferidas", e)
            null
        }
    }

    /** Menor que o prazo de [LeiturasContratoNoPrazo]. */
    internal var prazoProblemas: Duration = Duration.ofMillis(1000)

    /** O que o login pode ver. Papel de filial sem filial, ou vendedor sem codigo, nao casa com contrato nenhum. */
    private fun acesso(auth: User): Map<String, Any> = mapOf(
        "todos" to if (auth.isAdmin()) 1 else 0,
        "vendedor" to (AcessoLeituraDocumentoVenda.vendedorDaCarteira(auth) ?: NENHUM),
        "filiais" to (if (auth.listaContratosDaFilial()) auth.filiaisDeLeitura().sorted() else emptyList()).ifEmpty { listOf(NENHUM) })

    /** Busca por ID ignora o status: quem digita o numero do contrato nao precisa saber em que situacao ele esta. */
    private fun basicos(f: FiltrosContratos): Map<String, Any> = mapOf(
        "idContrato" to f.idContrato, "filial" to f.filial, "cliente" to f.cliente, "vendedorFiltro" to (f.vendedor ?: NENHUM),
        "status" to if (f.idContrato != -1) listOf(TODOS) else f.status?.sorted()?.map { it.name } ?: listOf(TODOS))

    private fun link(f: FiltrosContratos, ultimo: ContratoNaLista) = PREFIXO_LINK + listOf(
        "status" to (f.status?.sorted()?.joinToString(",") ?: TODOS), "idContrato" to f.idContrato, "filial" to f.filial, "cliente" to f.cliente,
        "vendedor" to (f.vendedor ?: ""), "filtros" to f.situacoes.sorted().joinToString(","),
        "apos" to "${ultimo.criado}_${ultimo.docEntry}",
    ).joinToString("&") { (nome, valor) -> "$nome=${URLEncoder.encode(valor.toString(), Charsets.UTF_8)}" }

    private fun contrato(l: Map<String, Any?>, problemas: Map<Int, List<String>>?): ContratoNaLista {
        val condicao = l["U_condicaoPagamento"]?.let { l.inteiro("U_condicaoPagamento") }
        val docEntry = l.inteiro("DocEntry")
        return ContratoNaLista(docEntry, l["DocNum"]?.let { l.inteiro("DocNum") }, l["Series"]?.toString(), l.inteiro("U_orderDocEntry"),
            l["OrderDocNum"]?.toString(), l["U_cardCode"].toString(), l["U_cardName"]?.toString(), l.inteiro("U_vendedor"),
            l["SalesEmployeeName"]?.toString(), l.inteiro("U_filial"), l["Bplname"]?.toString(), l.decimal("U_valorFrete"),
            l.decimal("U_valorProdutos"), l["U_Localidade"]?.let { l.inteiro("U_Localidade") }, l["U_RegiaoCode"]?.toString(), condicao,
            CondicaoPagamentoContratoService.nomeNaLista(condicao, l["CondicaoPagamentoNome"]?.toString()), l["U_status"].toString(),
            dataSap(l["U_dataCriacao"].toString()).toString(), l.decimal("Entregue"), l["AEntregar"]?.let { l.decimal("AEntregar") },
            l.inteiro("Desbalanceado") == 1, l.inteiro("Vencido") == 1, problemas?.let { it[docEntry].orEmpty() })
    }

    private fun consultar(nome: String, params: Map<String, Any?>, maxRows: Int) =
        odbc.consultarAte(SEGUNDOS_CONSULTA, SqlResource.carregar("odbc/$nome.sql"), params, maxRows).rows

    private fun Map<String, Any?>.decimal(campo: String): BigDecimal = this[campo]?.toString()?.toBigDecimal() ?: BigDecimal.ZERO
    private fun Map<String, Any?>.inteiro(campo: String): Int =
        requireNotNull(this[campo]) { "Lista de contratos sem $campo" }.toString().toBigDecimal().intValueExact()

    companion object {
        private const val TODOS = "todos"
        /** "todos" (nulo), um status ou varios separados por virgula. O que nao for status e recusado, nunca ignorado. */
        fun statusPedidos(texto: String): Set<Status>? =
            if (texto == TODOS) null else texto.split(",").map { Status.valueOf(it) }.toSet()
        /** Linhas por pagina. A consulta traz uma a mais (LIMIT 21) para saber se ha outra pagina. */
        private const val PAGINA = 20
        private const val MAX_LINHAS = 10_000
        /** Depois disso o sap-odbc cancela a consulta: a tela para de repetir em cerca de 16 s, e a que sobrar nao pode segurar o pool. */
        private const val SEGUNDOS_CONSULTA = 10
        /** A do aviso na linha so vale dentro de [prazoProblemas]. */
        private const val SEGUNDOS_AVISO = 2
        /** Nao e vendedor, filial nem contrato. */
        private const val NENHUM = -2
        private const val PREFIXO_LINK = "contratos?"
        private val CAMPOS_LINK = setOf("status", "idContrato", "filial", "cliente", "vendedor", "filtros", "apos")
    }
}
