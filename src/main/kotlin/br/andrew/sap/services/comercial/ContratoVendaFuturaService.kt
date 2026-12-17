package br.andrew.sap.services.comercial
import br.andrew.sap.model.self.vendafutura.CampoNovoVendaFutura
import br.andrew.sap.model.self.vendafutura.CamposNovosVendaFutura
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.OrderBy
import org.springframework.data.domain.Pageable
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.documents.DownPaymentService
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.time.LocalDate
import br.andrew.sap.services.rastreio.TipoCarimbo
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.model.dto.TituloVencidoDto

@Service
class ContratoVendaFuturaService(restTemplate: RestTemplate,
                                 val adiantamentoService : DownPaymentService,
                                 val sqlQueriesService : SqlQueriesService,
                                 env: SapEnvrioment,
                                 authService : AuthService,
                                 @Value("\${venda-futura.bloqueio-retirada-inadimplencia:true}")
                                 val bloqueioRetiradaInadimplencia: Boolean = true
) : EntitiesService<Contrato>(env,restTemplate, authService) {

    val logger = LoggerFactory.getLogger(ContratoVendaFuturaService::class.java)

    override val carimbo = TipoCarimbo.CONTRATO

    override fun path(): String {
        return "/b1s/v1/AR_CONTRATO_FUTURO"
    }

    /**
     * Toda leitura do contrato no Service Layer registra os campos novos que vieram na resposta
     * (CamposNovosVendaFutura.registrarLeituraDoContrato): se o SAP devolve U_tipoFrete/U_idTabela, o metadado
     * dele ja os conhece e o valor gravado tem que voltar no PUT da troca, que substitui o contrato inteiro.
     * Sem isso, uma sonda que falhou apagaria o tipo de frete e a tabela de preco ja gravados.
     */
    override fun getById(id: String): OData = super.getById(id).also { CamposNovosVendaFutura.registrarLeituraDoContrato(it) }

    override fun get(filter: Filter, order: OrderBy, page: Pageable): OData =
        super.get(filter, order, page).also { CamposNovosVendaFutura.registrarLeituraDoContrato(it) }

    fun getContratos(auth: User,
                     status : Status,
                     idContrato : Int = -1,
                     filial : Int = -1,
                     cliente : String = "-1"): OData? {

        val idContratoIsFilter = if(idContrato == -1)
            Int.MAX_VALUE
        else
            -1

        val filialIsFilter = if(filial == -1)
            Int.MAX_VALUE
        else
            -1

        val clienteIsFilter = if(cliente == "-1") "~" else ""

        val parameters = listOf(
            Parameter("superVendedor",auth.superVendedor()),
            Parameter("vendedor",auth.id),
            Parameter("status",status.toString()),

            Parameter("idContrato",idContrato),
            Parameter("idContratoIsFilter",idContratoIsFilter),

            Parameter("filial",filial),
            Parameter("filialIsFilter",filialIsFilter),

            Parameter("cliente",cliente),
            Parameter("clienteIsFilter",clienteIsFilter),

        )
        return sqlQueriesService.execute("contratos-vendafutura.sql", parameters)
    }

    /**
     * Contrato do UDO acrescido dos tres campos de exibicao que o UDO nao guarda: nome da
     * filial, nome do vendedor e DocNum do pedido de origem. Na listagem eles vem dos joins
     * da contratos-vendafutura.sql; sem repetir esses joins aqui, o detalhe aberto por link
     * direto (ou de contrato cujo status nao e o filtrado na lista, que por isso nunca esta
     * em memoria) mostrava Filial, Vendedor e Numero do Pedido em branco.
     *
     * A view falhar nao pode derrubar a tela: os tres campos sao rotulo, o contrato em si ja
     * veio. Nesse caso volta o contrato cru, como era antes.
     */
    fun getByIdComCabecalho(id: String): Contrato {
        val contrato = getById(id).tryGetValue<Contrato>()
        val docEntry = contrato.DocEntry ?: return contrato
        val cabecalho = try {
            sqlQueriesService
                .execute("contrato-cabecalho.sql", Parameter("idContrato", docEntry))
                ?.tryGetValues<ContratoCabecalho>()
                ?.firstOrNull()
        } catch (e: Exception) {
            logger.warn("Nao foi possivel carregar o cabecalho do contrato [$docEntry]", e)
            null
        } ?: return contrato

        contrato.Bplname = cabecalho.Bplname
        contrato.SalesEmployeeName = cabecalho.SalesEmployeeName
        contrato.OrderDocNum = cabecalho.OrderDocNum
        return contrato
    }

    /**
     * Verifica a inadimplencia somente nos titulos gerados pelo contrato informado. Titulos
     * vencidos de outros contratos ou de outras vendas do mesmo cliente nao bloqueiam a retirada.
     * A carencia de tres dias e a mesma usada pela regra geral de autorizacao de vendas.
     *
     * A v2 da view usa o U_vencimento_original do boleto quando existe: a troca liberada por
     * inadimplencia emite o boleto novo com outro vencimento, mas o atraso original continua valendo.
     */
    fun temTituloVencidoNoContrato(cardCode: String, idContrato: Int): Boolean {
        if (!bloqueioRetiradaInadimplencia || cardCode.isBlank())
            return false

        val parametros = listOf(
            Parameter("cardCode", "'$cardCode'"),
            Parameter("idContrato", idContrato),
            Parameter("dataLimite", "'${LocalDate.now().minusDays(3)}'")
        )
        val resultado = sqlQueriesService
            .execute(viewTituloVencidoContrato(), parametros)
            ?.tryGetValues<TituloVencidoDto>()
            ?: throw Exception("Não foi possível validar a inadimplência do contrato $idContrato.")
        return resultado.isNotEmpty()
    }

    /**
     * Devolve o contrato como o SAP respondeu. Sem o U_tipoFrete confirmado no SAP (CamposNovosVendaFutura) a
     * resposta volta sem ele: o tipo calculado do pedido volta para o objeto, senao o aviso de Incoterms x frete
     * trataria todo contrato novo como INDEFINIDO.
     */
    fun saveOnly(contrato: Contrato): Contrato {
        val resultado = get(Filter(
            "U_orderDocEntry",
            contrato.U_orderDocEntry,Condicao.EQUAL)
        ).tryGetValues<Contrato>()
        return if(resultado.size > 1)
            throw Exception("Nao e possivel criar contrado de vende de pedido que ja tem contrato. Pedido entry [${contrato.U_orderDocEntry}]")
        else if(resultado.size == 1)
            resultado.first().also { it.U_tipoFrete = it.U_tipoFrete ?: contrato.U_tipoFrete }
        else
            save(contrato).tryGetValue<Contrato>().also { it.U_tipoFrete = it.U_tipoFrete ?: contrato.U_tipoFrete }
    }

}

/**
 * Projecao da contrato-cabecalho.sql - so os rotulos que o UDO do contrato nao guarda.
 * ignoreUnknown porque o ObjectMapper do OData mantem o FAIL_ON_UNKNOWN_PROPERTIES ligado:
 * qualquer coluna a mais na view derrubaria o parse da linha inteira.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
class ContratoCabecalho(
    val DocEntry : Int?,
    val SalesEmployeeName : String?,
    val OrderDocNum : String?,
    val Bplname : String?
)

/** v2: mesmos parametros da v1, mas considera o vencimento original do boleto reemitido pela troca. */
const val VIEW_TITULO_VENCIDO_CONTRATO = "cliente-em-atraso-venda-futura-v2.sql"
const val VIEW_TITULO_VENCIDO_CONTRATO_V1 = "cliente-em-atraso-venda-futura.sql"

/**
 * A v2 le ODPI.U_vencimento_original. A v1 so vale quando a sonda viu que a coluna NAO existe no banco: ai nao ha
 * vencimento original gravado e a v1 da o mesmo resultado. Em qualquer outro caso (campo confirmado, sonda
 * pendente ou com falha) vale a v2: a SQLQuery roda direto no HANA, entao le o vencimento original ja gravado
 * mesmo com o metadado do Service Layer velho; e se a coluna faltar ela falha e a retirada fica bloqueada
 * (fail-closed), em vez de a v1 liberar uma divida renegociada.
 */
fun viewTituloVencidoContrato(): String =
    if (CamposNovosVendaFutura.ausenteNoBanco(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL)) VIEW_TITULO_VENCIDO_CONTRATO_V1
    else VIEW_TITULO_VENCIDO_CONTRATO
