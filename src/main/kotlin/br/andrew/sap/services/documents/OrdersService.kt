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

    fun fullSearchTextFallBack2(nextPage : String): NextLink<OrderSales>? {
        return sqlQueriesService.nextLink(nextPage)!!.tryGetNextValues()
    }

    fun FindLoadOrders(idOrdemCarregamento: String): NextLink<OrderSales>? {
        val parameters = listOf(
                Parameter("U_ORD_CARREGAMENTO", idOrdemCarregamento)
                )
        return sqlQueriesService
            .execute("ord-carregamento.sql", parameters)
            ?.tryGetNextValues()
    }

    fun SearchLocality(search: String): NextLink<Localidade>? {
        val titleCase = search.split(" ").joinToString(" ") { it.lowercase().replaceFirstChar { c -> c.uppercase() } }
        val searchParam = "%${Parameter.termoLike(titleCase)}%"
        logger.info("SearchLocality: entrada='$search' parametro='$searchParam'")
        val parameters = listOf(
            Parameter("search", searchParam)
        )
        return sqlQueriesService
            .execute("search-locality.sql", parameters)
            ?.tryGetNextValues()
    }

    fun listar(auth: User, status: DocumentStatus?, filial: Int?, cliente: String?, data: String?, docNum: Int? = null): NextLink<OrderSalesListItem> {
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
            Parameter("vendedor", auth.id),
            Parameter("status", statusDb),
            Parameter("statusIsFilter", statusIsFilter),
            Parameter("filial", filial ?: -1),
            Parameter("filialIsFilter", filialIsFilter),
            Parameter("cliente", cliente ?: "-1"),
            Parameter("clienteIsFilter", clienteIsFilter),
            Parameter("data", data ?: "2000-01-01"),
            Parameter("docNum", docNum ?: -1),
            Parameter("docNumIsFilter", if (docNum != null) -1 else Int.MAX_VALUE),
        )
        //v2 = v1 + :docNum; a v1 fica congelada para a API antiga (ver views/README.md)
        return sqlQueriesService.execute("pedidos-listar-v2.sql", parameters)
            ?.tryGetNextValues<OrderSalesListItem>() ?: NextLink(emptyList(), "")
    }

    fun listarLinhas(docEntry: Int): List<OrderSalesLineItem> {
        return sqlQueriesService.execute("pedido-linhas.sql", Parameter("docEntry", docEntry))
            ?.tryGetValues<OrderSalesLineItem>() ?: emptyList()
    }

    fun listarNextLink(nextLink: String): NextLink<OrderSalesListItem> {
        return sqlQueriesService.nextLink(nextLink)
            ?.tryGetNextValues<OrderSalesListItem>() ?: NextLink(emptyList(), "")
    }

    fun getPedidosBy(idOrdemCarregamento: Int): List<OrderSales> {
        val filter = Filter(mutableListOf(
            Predicate("U_ORD_CARREGAMENTO", idOrdemCarregamento, Condicao.EQUAL),
        ))
        return getAll(OrderSales::class.java,filter)
    }
}
