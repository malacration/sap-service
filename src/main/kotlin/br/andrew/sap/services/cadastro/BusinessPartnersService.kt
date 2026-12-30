package br.andrew.sap.services.cadastro
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.bank.PaymentMethod
import br.andrew.sap.model.dto.ContasReceberDto
import br.andrew.sap.model.dto.TituloVencidoDto
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.partner.*
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.LinkPagina
import br.andrew.sap.services.abstracts.PaginaBusca
import br.andrew.sap.services.abstracts.SqlQueriesService
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.http.RequestEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.*
import br.andrew.sap.services.security.AuthService

@Service
class BusinessPartnersService(
    val sqlQueriesService : SqlQueriesService,
    env: SapEnvrioment,
    restTemplate: RestTemplate,
     authService: AuthService) :
        EntitiesService<BusinessPartner>(env, restTemplate, authService) {
    override fun path(): String {
        return "/b1s/v1/BusinessPartners"
    }

    fun addPaymentMethod(cardCode: String, idFormaPagamento: String): OData? {
        val bp: BusinessPartner = BusinessPartner().also {
            it.setBPPaymentMethods(listOf(PaymentMethod(idFormaPagamento)))
        }
        return update(bp, "'${cardCode}'")
    }

    fun addBusinesPlace(cardCode: String, idBusinesPlace: String): OData? {
        val bp: BusinessPartner = BusinessPartner().also {
            it.bpBranchAssignment = listOf(BPBranchAssignment().also {
                it.BPCode = cardCode
                it.bplid = idBusinesPlace
                it.DisabledForBP = Cancelled.tNO
            })
        }
        return update(bp, "'${bp.cardCode}'")
    }

    /**
     * O service layer substitui a colecao BPAddresses inteira no patch, por isso
     * lemos o parceiro, trocamos a localidade do endereco e reenviamos todos.
     *
     * A chave de endereco no SAP e (AddressName, AddressType), NAO so o nome: o mesmo nome pode
     * existir nos dois tipos. Casar so pelo nome pegava o primeiro da lista - cliente com um
     * "COBRANCA" de cobranca e outro "COBRANCA" de entrega recebia a localidade no endereco
     * errado, sempre no de cobranca.
     */
    fun atualizaLocalidadeEndereco(cardCode: String, addressName: String, addressType: AddresType,
                                   localidade: Int?): BusinessPartner {
        val bp = getById("'$cardCode'").tryGetValue<BusinessPartner>()
        val enderecos = bp.getAddresses()
        val endereco = enderecos.firstOrNull { it.addressName == addressName && it.addressType == addressType }
            ?: throw Exception("Endereco $addressName do tipo ${addressType.cardType} nao encontrado no parceiro $cardCode")
        endereco.U_Localidade = localidade
        update(BusinessPartner().also { it.setAddresses(enderecos) }, "'$cardCode'")
        return getById("'$cardCode'").tryGetValue()
    }

    fun atualizaKey(key: String, bp: BusinessPartner): OData? {
        return update(
            "{" +
                    " \"U_keyUpdate\" : \"$key\", " +
                    " \"U_fazer_fluxo_prazo\" : 0 " +
                    "}", "'${bp.cardCode}'"
        )
    }

    /** O link vale uma vez. Corpo proprio: no BusinessPartner a chave nunca vai no JSON. */
    fun limpaKey(cardCode: String): OData? = update("{\"U_keyUpdate\": \"\"}", "'$cardCode'")

    fun atualizaDataSerasa(date: Date, bp: BusinessPartner): OData? {
        val strDate = SimpleDateFormat("yyyy-MM-dd").format(date)
        return update(
            "{" +
                    " \"U_dataSerasa\" : \"$strDate\" " +
                    "}", "'${bp.cardCode}'"
        )
    }

    fun getByCpfCnpj(cpfCnpj: String, type: BusinessPartnerType): BusinessPartner {
        val url = env.host + "/b1s/v1/"
        var uri =
            "${url}SQLQueries('parceiro.sql')/List?valor='${CpfCnpj(cpfCnpj).getWithMask()}'&type='${type.getForSql()}'"
        val request = RequestEntity
            .get(uri)
            .header("cookie", session().cookieHeader())
            .build()
        val odata = restT.exchange(request, OData::class.java)
            .body?.tryGetValues<BusinessPartner>()
            ?: throw Exception("O ${CpfCnpj(cpfCnpj).getWithMask()} não foi encontrado")
        return getById(
            "'${odata.firstOrNull()?.cardCode ?: throw Exception("O ${CpfCnpj(cpfCnpj).getWithMask()} não foi encontrado")}'"
        )
            .tryGetValue<BusinessPartner>()
    }

    //TODO melhorar depois
    fun fullSearchText(fullText: String, auth: Authentication): NextLink<BusinessPartnerSlin> {
        val request = RequestEntity
            .get(env.host + "/b1s/v1/sml.svc/CLIENTE_VENDEDORParameters(searchText='$fullText',vendedor=${auth.principal})/CLIENTE_VENDEDOR")
            .header("cookie", session().cookieHeader())
            .build()
        return restT.exchange(request, OData::class.java).body!!.tryGetNextValues()
    }

    fun fullSearchTextFallBack(fullText: String, user: User): NextLink<BusinessPartnerSlin> {
        return fullSearchTextNoEscopo(fullText, user.superVendedor(), user.vendedorDoRecorte())
    }

    /**
     * Busca sem o recorte da carteira do vendedor. Para tela cujo perfil ja enxerga documento de
     * qualquer cliente (o download em lote de NF-e): ali o recorte so impediria de achar o
     * cliente no filtro. Nao serve para tela de venda.
     */
    fun fullSearchTextTodosClientes(fullText: String, user: User): NextLink<BusinessPartnerSlin> {
        return fullSearchTextNoEscopo(fullText, Int.MAX_VALUE, user.principal)
    }

    private fun fullSearchTextNoEscopo(texto: String, superVendedor: Int, vendedor: Any): NextLink<BusinessPartnerSlin> {
        val busca = PaginaBusca.de(texto, "parceiro-full-search-text.sql", "valor", ::termoDigitado)
        return busca.comLinkProprio(busca.consultar(sqlQueriesService, listOf(
            Parameter("superVendedor", superVendedor),
            Parameter("vendedor", vendedor))).tryGetNextValues())
    }

    //Termo em maiusculo: o HANA e case sensitive no LIKE, e o normalizador deixa CardName
    //todo em caixa alta - buscar "fulano" nao acharia "FULANO EXEMPLO". CardCode e TaxId, os
    //outros campos que a view casa, ja sao maiusculos/numericos, entao nada se perde.
    //O ramo de CPF/CNPJ e so digito e nao passa por aqui.
    private fun termoDigitado(texto: String) =
        if (texto.toDoubleOrNull() == null) texto.replace("*", "%").uppercase(Locale.ROOT) else CpfCnpj(texto).getWithMask()

    /**
     * CardCode do cliente que ja tem esse CPF/CNPJ, ou null - aqui "nao achou" e a resposta
     * esperada. Nao usa a parceiro.sql do getByCpfCnpj: ela so olha CardCode 'CLI%'. Esta procura
     * qualquer cliente (CardType C) e aceita o documento gravado com ou sem mascara.
     */
    fun cardCodeDoCpfCnpj(cpfCnpj: String): String? {
        val documento = CpfCnpj(cpfCnpj)
        return sqlQueriesService
            .execute("parceiro-cliente-por-documento.sql", listOf(
                Parameter("comMascara", "'${documento.getWithMask()}'"),
                Parameter("semMascara", "'${documento.value}'")))
            ?.tryGetValues<BusinessPartner>()
            ?.firstOrNull()
            ?.cardCode
    }

    fun searchBusinessPartners(search: String): List<BusinessPartnerSlin> {
        if (search.isBlank()) {
            throw IllegalArgumentException("O parâmetro de busca não pode estar vazio.")
        }

        //mesma razao do fullSearchTextFallBack: LIKE case sensitive contra nome ja normalizado
        val busca = if (search.toDoubleOrNull() == null) search.replace("*", "%").uppercase(Locale.ROOT) else CpfCnpj(search).getWithMask()
        val parametros = listOf(
            Parameter("valor", "'%${Parameter.termoLike(busca)}%'")
        )

        val result: NextLink<BusinessPartnerSlin> = sqlQueriesService
            .execute("parceiro-limitado-cpf.sql", parametros)!!
            .tryGetNextValues()

        return result.content
    }

    fun findAllBySalePerson(idSalesPerson: Int, page: Pageable): Page<BusinessPartner> {
        val filter = Filter((mutableListOf(Predicate("SalesPersonCode", idSalesPerson, Condicao.EQUAL))))
        return get(filter).tryGetPageValues<BusinessPartner>(page)
    }

    fun modificarVendedor(businessPartners: BusinessPartner, idSalesPerson: Int): BusinessPartner {
        return businessPartners.also {
            val json =
                "{ \n" +
                        "                    \"SalesPersonCode\" : \"${idSalesPerson}\"\n" +
                        "                }"
            this.update(json, "'${it.cardCode}'")
        }
    }

    fun findBusinessPartnersBySalesPersonCode(salesPersonCode: Int, page: Pageable): Page<BusinessPartner>? {
        val filter = Filter(
            Predicate("SalesPersonCode", salesPersonCode, Condicao.EQUAL)
        )
        val result = get(filter, page)
        return result.tryGetPageValues<BusinessPartner>(page)
    }

    fun proximaPaginaContasReceber(link: String): NextLink<ContasReceberDto> =
        LINK_CONTAS_RECEBER.ler(link).let { getContasReceberByCardCode(it.valores.single(), it.pular) }

    fun getContasReceberByCardCode(cardCode: String, pular: Int = 0): NextLink<ContasReceberDto> {
        if (cardCode.isBlank()) {
            throw IllegalArgumentException("O parâmetro 'cardCode' não pode estar vazio.")
        }

        val parametros = listOf(
            Parameter("cardCode", "'${LinkPagina.exigirSeguro(cardCode)}'")
        )

        val result: NextLink<ContasReceberDto> = sqlQueriesService
            .execute("contas-receber.sql", parametros + LinkPagina.posicao(pular))!!
            .tryGetNextValues()

        return LINK_CONTAS_RECEBER.montar(result, listOf(cardCode), pular)
    }

    //cliente com titulo vencido ha mais de 3 dias ainda com saldo em aberto - usado pelo
    //motor de regras de autorizacao (ClienteEmAtrasoRegra)
    //
    //cliente-em-atraso.sql olha o saldo residual da PROPRIA linha (JDT1.BalDueDeb), nao a
    //existencia de reconciliacao. O anti-join antigo (ITR1/OITR ligado so por TransId)
    //escondia o titulo quando qualquer linha da transacao tinha reconciliacao: pagar a
    //parcela 1 de uma nota sumia com as demais parcelas vencidas, e pagamento parcial
    //contava como quitado. So debito: pagamento a conta nao reconciliado (credito) nao e
    //titulo em atraso. Os comentarios ficam aqui porque view SQL nao pode ter comentario.
    fun temTituloVencido(cardCode: String): Boolean {
        if (cardCode.isBlank())
            return false

        //SQLQueries do service layer nao suporta ADD_DAYS/NOW() (erro 701 "Cannot
        //support this function or expression") - a data limite e calculada aqui e
        //passada como parametro, mesmo padrao ja usado em ParcelasAbertoService/titulos.sql
        val dataLimite = LocalDate.now().minusDays(3)
        val parametros = listOf(
            Parameter("cardCode", "'$cardCode'"),
            Parameter("dataLimite", "'$dataLimite'")
        )

        val result: NextLink<TituloVencidoDto> = sqlQueriesService
            .execute("cliente-em-atraso.sql", parametros)!!
            .tryGetNextValues()

        return result.content.isNotEmpty()
    }

    private companion object {
        val LINK_CONTAS_RECEBER = LinkPagina("contas-receber.sql", "cardCode")
    }
}
