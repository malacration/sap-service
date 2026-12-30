package br.andrew.sap.services.stock

import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.calculadora.LastPrice
import br.andrew.sap.model.calculadora.CteDaNf
import br.andrew.sap.model.calculadora.CustoUltimaCompra
import br.andrew.sap.model.calculadora.NfDoCte
import br.andrew.sap.model.calculadora.UltimaNfEntrada
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.estoque.Item
import br.andrew.sap.model.calculadora.Produto
import br.andrew.sap.model.calculadora.ProdutoSelecao
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.PaginaBusca
import br.andrew.sap.services.abstracts.SqlQueriesService
import org.springframework.cache.CacheManager
import org.springframework.cache.annotation.Cacheable
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

/**
 * A view fica no SAP, nao na aplicacao, e o nome do arquivo e o sqlCode dela - ou seja, ela e
 * GLOBAL e compartilhada por todas as APIs que apontam pra mesma company. Quando a v7.1
 * acrescentou o :superVendedor em produto-tabela.sql, o boot reescreveu a view no SAP e a versao
 * anterior da API, que continua chamando a mesma consulta sem esse parametro, parou de buscar
 * produto. Por isso a consulta nova mora num arquivo proprio: produto-tabela.sql ficou congelada
 * como contrato da API antiga. A v3 e a v2 com ordem fixa: a busca e lida de 20 em 20, e sem ordem o SAP pode repetir ou pular
 * linha entre as paginas. Ver src/main/resources/views/README.md.
 */
private const val VIEW_PRODUTO_TABELA = "produto-tabela-v3.sql"

@Service
open class ItemsService(
    env : SapEnvrioment,
    restTemplate: RestTemplate,
    authService: AuthService,
    val sqlQueriesService: SqlQueriesService,
    val cacheManager : CacheManager,
    private val odbc: OdbcClient,
) : EntitiesService<Item>(env, restTemplate,authService) {

    override fun path(): String {
        return "/b1s/v1/Items"
    }

    fun getPriceBase(itemCode: Product, priceListId : Int): Double {
        return getPriceBase(itemCode.id, priceListId)
    }

    fun getPriceBase(itemCode: String, priceListId : Int): Double {
        return getById("'$itemCode'")
            .tryGetValue<Item>()
            .itemPrices.filter { it.PriceList == priceListId }
            .firstOrNull()?.Price ?: throw Exception("Price[$priceListId] not found; ItemCode[$itemCode]")
    }

    /**
     * Busca de produtos para venda. A tabela de preco disponivel e limitada pelo @LIBERAPARA do
     * vendedor (por filial ou nominalmente), exceto para super vendedor - admin/vendedor_admin,
     * onde User.superVendedor() vale Int.MAX_VALUE e produto-tabela-v3.sql libera todas as tabelas
     * pelo "PriceList" < :superVendedor. Para vendedor comum superVendedor e -1 e a comparacao
     * nunca e verdadeira, mantendo a restricao. Mesmo idioma de contratos-vendafutura.sql e
     * parceiro-full-search-text.sql.
     *
     * Importa para o modo spring.security.disable=true: o usuario falso tem SlpCode -1, que nao
     * existe em OSLP nem em @LIBERAPARA - sem o vinculo de vendedor_admin a busca volta vazia.
     */
    fun fullSearchText(keyWord: String, usuario: User, branchId: Int): NextLink<Product> {
        // o id do login pode ser o codigo do colaborador, igual ao de outro vendedor
        val vendedor = usuario.vendedorDoRecorte().toIntOrNull() ?: throw Exception("O ID do seu login contem algum erro ${usuario.id}")
        return fullSearchText(keyWord, vendedor, branchId, usuario.superVendedor())
    }

    fun fullSearchText(keyWord : String, idVendedor : Int, branchId : Int, superVendedor : Int = -1): NextLink<Product> {
        val busca = PaginaBusca.de(keyWord, VIEW_PRODUTO_TABELA, "search") { it.replace("*", "%").uppercase() }
        return busca.comLinkProprio(busca.consultar(sqlQueriesService, listOf(
            Parameter("zero",0),
            Parameter("yes","'Y'"),
            Parameter("vendedor",idVendedor),
            Parameter("branchId",branchId),
            Parameter("superVendedor",superVendedor))).tryGetNextValues())
    }

    fun produtosComEstrutura(prefix : String): List<ProdutoSelecao> {
        val parameters = listOf(
            Parameter("search","'$prefix%'"),
        )
        return sqlQueriesService.getAll<ProdutoSelecao>("calculadora-produtos.sql", parameters)
    }

    companion object{
        var produtos : MutableSet<Produto> = mutableSetOf()
    }

    fun getAllCached(itemCodes : List<String>): List<Produto> {
        val produtosParaProcurar = itemCodes.filter { !produtos.map { it.ItemCode }.contains(it) }
        val itensCacheado = produtos.filter { itemCodes.contains(it.ItemCode) }
        val itensNovos = if(produtosParaProcurar.isEmpty())
                listOf()
            else
                getAll(Produto::class.java,Filter("ItemCode", produtosParaProcurar, Condicao.IN))
        produtos.addAll(itensNovos)
        return itensNovos+itensCacheado.toList()
    }


    fun getLastPrice(itens : String, deposito : String): List<LastPrice> {
        val mapper = OData().mapper
        val precos = odbc.consultar(SqlResource.carregar("odbc/item-last-prices.sql"), mapOf("item" to itens, "deposito" to deposito), 10).rows
            .map { mapper.convertValue(it, LastPrice::class.java) }
        if (precos.isEmpty()) return precos
        //ultima NF de entrada do item + frete dos CTes vinculados a ela. Regra do rateio em CustoUltimaCompra
        val nf = sqlQueriesService.execute("item-ultima-nf-entrada.sql", Parameter("item", itens))!!
            .tryGetValues<UltimaNfEntrada>().firstOrNull() ?: return precos
        val ctes = sqlQueriesService.getAll<CteDaNf>("nf-entrada-ctes.sql", listOf(Parameter("docEntry", nf.DocEntry)))
            .map { cte -> cte to sqlQueriesService.getAll<NfDoCte>("cte-nfs-entrada.sql", listOf(Parameter("cte", cte.DocEntry))) }
        val custo = CustoUltimaCompra.calcular(nf, ctes)
        precos.forEach {
            it.PrecoUltimaNfUnEstoque = custo.precoUnEstoque
            it.FreteUltimaNf = custo.frete
            it.FreteUnEstoque = custo.freteUnEstoque
            it.CustoComFreteUnEstoque = custo.custoComFreteUnEstoque
            it.UltimaNf = nf
            it.QtdCtesUltimaNf = ctes.size
        }
        return precos
    }


    fun fullItemSearch(keyWord: String): NextLink<Product>{
        val busca = PaginaBusca.de(keyWord, "search-product.sql", "item") { it.replace("*", "%").uppercase() }
        return busca.comLinkProprio(busca.consultar(sqlQueriesService, listOf(Parameter("zero",0))).tryGetNextValues())
    }
}
