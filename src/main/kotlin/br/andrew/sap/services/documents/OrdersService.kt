package br.andrew.sap.services.documents

import org.slf4j.LoggerFactory
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.cadastro.Localidade
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.dto.OrderSalesLineItem
import br.andrew.sap.model.dto.OrderSalesListItem
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.rastreio.TipoCarimbo
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.abstracts.ClosableEntitiesService
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.LinkPagina
import br.andrew.sap.services.abstracts.PaginaBusca
import br.andrew.sap.services.comercial.PedidoRecusadoException
import br.andrew.sap.services.abstracts.SqlQueriesService
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate

@Service
class OrdersService(val sqlQueriesService : SqlQueriesService, env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService) :
        EntitiesService<Document>(env, restTemplate, authService), ClosableEntitiesService<OrderSales> {
    val logger = LoggerFactory.getLogger(OrdersService::class.java)

    override val carimbo = TipoCarimbo.DOCUMENTO

    override fun path(): String {
        return "/b1s/v1/Orders"
    }

    fun getByContrato(contrato: Contrato, page : Pageable = Pageable.unpaged()): Page<Document> {
        return getByContrato(
            contrato.DocEntry ?: throw Exception("O id do contrato nao pode sere nulo"),
            page
        )
    }

    fun getByContrato(idContrato: Int, page : Pageable = Pageable.unpaged()): Page<Document> {
        val filter = Filter(mutableListOf(
            Predicate("U_venda_futura", idContrato, Condicao.EQUAL),
            Predicate("DocumentStatus", DocumentStatus.bost_Open,Condicao.EQUAL),
        ))
        return get(filter).tryGetPageValues<Document>(page)
    }

    fun FindLoadOrders(idOrdemCarregamento: String): NextLink<OrderSales>? = pedidosDaOrdem(idOrdemCarregamento, 0)

    fun proximaPaginaDaOrdem(link: String): NextLink<OrderSales> =
        LINK_ORDEM.ler(link).let { pedidosDaOrdem(it.valores.single(), it.pular) } ?: NextLink(emptyList(), "")

    private fun pedidosDaOrdem(ordem: String, pular: Int): NextLink<OrderSales>? = sqlQueriesService
        .execute("ord-carregamento.sql", listOf(Parameter("U_ORD_CARREGAMENTO", LinkPagina.exigirSeguro(ordem))) + LinkPagina.posicao(pular))
        ?.tryGetNextValues<OrderSales>()?.let { LINK_ORDEM.montar(it, listOf(ordem), pular) }

    fun SearchLocality(search: String): NextLink<Localidade>? {
        val busca = PaginaBusca.de(search, "search-locality.sql", "search") {
            it.split(" ").joinToString(" ") { palavra -> palavra.lowercase().replaceFirstChar { c -> c.uppercase() } }
        }
        return busca.comLinkProprio(busca.consultar(sqlQueriesService).tryGetNextValues())
    }

    fun listar(auth: User, status: DocumentStatus?, filial: Int?, cliente: String?, data: String?, docNum: Int? = null, pular: Int = 0): NextLink<OrderSalesListItem> {
        val filtros = listOf(status ?: "", filial ?: "", cliente ?: "", data ?: "", docNum ?: "")
        //buscando um pedido pelo numero, a data e o status da tela nao podem esconder ele
        val status = if (docNum != null) null else status
        val data = if (docNum != null) null else data
        val statusDb = when (status) {
            DocumentStatus.bost_Open -> "O"
            DocumentStatus.bost_Close -> "C"
            else -> "X"
        }
        val superVendedor = if (auth.isListAllBusinessPartner()) Int.MAX_VALUE else -1
        val filialIsFilter = if (filial != null) -1 else Int.MAX_VALUE
        val clienteIsFilter = if (cliente != null) "" else "~"
        // statusIsFilter: "~" bypasses (DocStatus < '~' is always true); "" blocks (DocStatus < '' is never true)
        val statusIsFilter = if (status == null) "~" else ""

        val parameters = listOf(
            Parameter("superVendedor", superVendedor),
            Parameter("vendedor", auth.vendedorDoRecorte()),
            Parameter("status", statusDb),
            Parameter("statusIsFilter", statusIsFilter),
            Parameter("filial", filial ?: -1),
            Parameter("filialIsFilter", filialIsFilter),
            Parameter("cliente", cliente?.let(LinkPagina::exigirSeguro) ?: "-1"),
            Parameter("clienteIsFilter", clienteIsFilter),
            Parameter("data", data?.let(LinkPagina::exigirSeguro) ?: "2000-01-01"),
            Parameter("docNum", docNum ?: -1),
            Parameter("docNumIsFilter", if (docNum != null) -1 else Int.MAX_VALUE),
        )
        //v2 = v1 + :docNum; a v1 fica congelada para a API antiga (ver views/README.md)
        val lida = sqlQueriesService.execute("pedidos-listar-v2.sql", parameters + LinkPagina.posicao(pular))
            ?.tryGetNextValues<OrderSalesListItem>() ?: return NextLink(emptyList(), "")
        return LINK_LISTA.montar(lida, filtros, pular)
    }

    fun listarLinhas(docEntry: Int): List<OrderSalesLineItem> {
        return sqlQueriesService.execute("pedido-linhas.sql", Parameter("docEntry", docEntry))
            ?.tryGetValues<OrderSalesLineItem>() ?: emptyList()
    }

    /** Do link so vem o que a tela filtrou; o vendedor e o de quem pede. */
    fun proximaPaginaDaLista(auth: User, link: String): NextLink<OrderSalesListItem> {
        val pagina = LINK_LISTA.ler(link)
        val (status, filial, cliente, data, docNum) = pagina.valores.map { it.ifEmpty { null } }
        fun numero(valor: String?) = valor?.let { it.toIntOrNull() ?: throw PedidoRecusadoException("Página inválida; faça a busca de novo") }
        val situacao = status?.let { nome -> DocumentStatus.entries.firstOrNull { it.name == nome }
            ?: throw PedidoRecusadoException("Página inválida; faça a busca de novo") }
        return listar(auth, situacao, numero(filial), cliente, data, numero(docNum), pagina.pular)
    }

    private companion object {
        val LINK_ORDEM = LinkPagina("ord-carregamento.sql", "U_ORD_CARREGAMENTO")
        val LINK_LISTA = LinkPagina("pedidos-listar-v2.sql", "status", "filial", "cliente", "data", "docNum")
    }
}
