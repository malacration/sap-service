package br.andrew.sap.controllers.cadastro

import br.andrew.sap.model.sap.partner.AddresType
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.sistema.Attachment
import br.andrew.sap.model.cadastro.ContactOpaque
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.FormaPagamentoService
import br.andrew.sap.model.sap.partner.BPBranchAssignment
import org.springframework.beans.factory.annotation.Value
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.dto.ContasReceberDto
import br.andrew.sap.model.enums.YesNo
import br.andrew.sap.model.forca.Cliente
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.sap.partner.BusinessPartnerCrossJoin
import br.andrew.sap.model.sap.partner.BusinessPartnerSlin
import br.andrew.sap.model.sap.partner.BusinessPartnerType
import br.andrew.sap.model.sap.partner.BPFiscalTaxID
import br.andrew.sap.model.sap.partner.CpfCnpj
import br.andrew.sap.model.sap.partner.ReferenciaComercial
import br.andrew.sap.services.*
import br.andrew.sap.services.abstracts.Entidade
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.security.OneTimePasswordService
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PostAuthorize
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.cadastro.FormularioCadastroPublico
import br.andrew.sap.services.cadastro.ReferenciaComercialService
import br.andrew.sap.services.cadastro.AtualizacaoCadastralService
import br.andrew.sap.services.cadastro.LinkAtualizacaoCadastral
import br.andrew.sap.services.cadastro.SalesPersonsService
import br.andrew.sap.controllers.sistema.AttachmentController

@RestController
@RequestMapping("business-partners")
class BusinessPartnersController(
    val service : BusinessPartnersService,
    val orderService : OrdersService,
    val quotationsService: QuotationsService,
    val refService : ReferenciaComercialService,
    val atualizacao: AtualizacaoCadastralService,
    val anexoController : AttachmentController,
    val otpService: OneTimePasswordService,
    val salesPersonsService: SalesPersonsService,
    val formaPagamentoService: FormaPagamentoService,
    //Filiais (BPLId) em que o cliente novo da tela nasce. Sem a propriedade nao vai
    //BPBranchAssignment e o SAP vincula todas as filiais do banco - inclusive as de outras empresas
    @Value("\${cadastro.parceiro.filiais:}") val filiaisNovoParceiro : List<Int> = listOf()
) {

    @GetMapping()
    fun get(): OData {
        val resposta = service.get()
        // resposta crua do SAP: aqui a chave do link publico nao passa pelo BusinessPartner, que a esconde
        (resposta["value"] as? List<*>)?.let { linhas ->
            resposta["value"] = linhas.map { linha -> (linha as? Map<*, *>)?.filterKeys { it != "U_keyUpdate" } ?: linha }
        }
        return resposta
    }

    @GetMapping("{id}")
    fun getById(@PathVariable id : String): BusinessPartner {
        return service.getById("'$id'").tryGetValue()
    }

    //addressType e obrigatorio de proposito: a chave do endereco no SAP e (nome, tipo), e sem ele
    //o update escrevia no primeiro endereco de mesmo nome - ver atualizaLocalidadeEndereco.
    @PutMapping("{cardCode}/enderecos/{addressName}/localidade")
    fun atualizaLocalidadeEndereco(@PathVariable cardCode : String,
                                   @PathVariable addressName : String,
                                   @RequestParam(name = "addressType") addressType : AddresType,
                                   @RequestParam(name = "localidade", required = false) localidade : Int?): BusinessPartner {
        //0 limpa o vinculo, o service layer nao aceita null em campo numerico de usuario
        return service.atualizaLocalidadeEndereco(cardCode, addressName, addressType, localidade ?: 0)
    }

    @PostMapping("search")
    fun search(@RequestBody keyWord : String, auth : Authentication): NextLink<BusinessPartnerSlin> {
        if(auth is User)
            return service.fullSearchTextFallBack(keyWord,auth)
        return NextLink(listOf(),"")
    }

    @GetMapping("search-vendedor")
    fun searchVendedor(@RequestParam search: String): List<BusinessPartnerSlin> {
        return service.searchBusinessPartners(search)
    }

    //Fornecedores (CardType S), sem recorte de carteira: busca de transportadora da ordem de carregamento.
    //Mesma consulta do search-vendedor, que apesar do nome tambem so traz fornecedor (parceiro-limitado-cpf.sql).
    @GetMapping("search-fornecedor")
    fun searchFornecedor(@RequestParam search: String): List<BusinessPartnerSlin> {
        return service.searchBusinessPartners(search)
    }

    @GetMapping("/key/{hashcode}")
    fun getPnByHashUpdate(@PathVariable hashcode : String): BusinessPartner {
        return donoDaChave(hashcode).also { it.referencias = referenciasDe(it.cardCode!!) }
    }

    /**
     * Rota publica: a chave entra no filtro do SAP, e uma aspa nela mudaria a consulta. So passa o formato que o sistema gera.
     * A recusa e sempre a mesma: respostas diferentes diriam a quem nao tem login se a consulta achou alguem.
     */
    private fun donoDaChave(hashcode: String): BusinessPartner {
        if(!AtualizacaoCadastralService.chaveValida(hashcode))
            throw LinkInvalidoException()
        return service.get(Filter(Predicate("U_keyUpdate",hashcode,Condicao.EQUAL)))
            .tryGetValues<BusinessPartner>()
            .firstOrNull()?.takeIf { it.U_keyUpdate == hashcode } ?: throw LinkInvalidoException()
    }

    private fun referenciasDe(cardCode: String): ReferenciaComercial =
        refService.getByCardCode(cardCode) ?: refService.save(ReferenciaComercial(cardCode)).tryGetValue()

    /**
     * Rota publica: a chave so altera o cliente dono dela, e so os campos do formulario ([FormularioCadastroPublico]). Qualquer
     * codigo de outro cliente no corpo recusa tudo, antes de gravar. O link vale uma vez: a tela envia os anexos antes.
     */
    @PostMapping("/key/{hashcode}")
    fun setHashUpdat(@PathVariable hashcode : String, @RequestBody bp : BusinessPartner): OData? {
        val atual = donoDaChave(hashcode)
        val dono = atual.cardCode!!
        val ref = bp.referencias
        val codigos = listOf(bp.cardCode, ref?.U_cardCode) + bp.getAddresses().map { it.getBPCode() } + bp.ContactEmployees.map { it.CardCode }
        if(codigos.any { !it.isNullOrBlank() && it != dono })
            throw ClienteDeOutraChaveException()
        if(ref != null){
            val refAtual = referenciasDe(dono)
            if(!ref.Code.isNullOrBlank() && ref.Code != refAtual.Code)
                throw ClienteDeOutraChaveException()
            refService.update(FormularioCadastroPublico.referencias(refAtual, ref),"'${refAtual.Code}'")
        }
        val cadastro = FormularioCadastroPublico.cadastro(atual, bp)
        cadastro.clearDataNotAllowUpdated()
        // so depois de gravar: se algo falhou, o cliente ainda pode enviar de novo pelo mesmo link
        return service.update(cadastro,"'$dono'").also { service.limpaKey(dono) }
    }

    class ClienteDeOutraChaveException : RuntimeException("Este link não permite alterar o cadastro de outro cliente.")

    // status proprio: o handler global transformaria em 500 e mandaria mensagem ao Telegram
    @ExceptionHandler(ClienteDeOutraChaveException::class)
    fun onClienteDeOutraChave(e: ClienteDeOutraChaveException): ResponseEntity<Map<String, String?>> =
        ResponseEntity.status(HttpStatus.FORBIDDEN).body(mapOf("message" to e.message))

    class LinkInvalidoException : RuntimeException("Parceiro não encontrado ou link inválido")

    @ExceptionHandler(LinkInvalidoException::class)
    fun onLinkInvalido(e: LinkInvalidoException): ResponseEntity<Map<String, String?>> =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(mapOf("message" to e.message))

    @PostMapping("/key/{hashcode}/attachment")
    fun uploadCardCode(@PathVariable hashcode : String, @RequestParam("file") file : MultipartFile) {
        val pm = getPnByHashUpdate(hashcode)
        val attachment = Attachment(file)
        anexoController.upload(attachment,pm.cardCode!!)
    }

    @GetMapping("/key/{cardCode}/create")
    fun generateKeyLinkForCardCode(@PathVariable cardCode : String, auth: Authentication): String =
        atualizacao.atualizaCardCode(clienteDoLink(cardCode, auth))

    /** Para a tela. POST porque troca a chave do cliente: o link anterior deixa de valer. */
    @PostMapping("/key/{cardCode}/create")
    fun gerarLinkAtualizacao(@PathVariable cardCode : String, auth: Authentication): LinkAtualizacaoCadastral =
        atualizacao.gerarPelaTela(clienteDoLink(cardCode, auth))

    private fun clienteDoLink(cardCode: String, auth: Authentication): BusinessPartner {
        val cliente = try {
            service.getById("'${cardCode.replace("'", "''")}'").tryGetValue<BusinessPartner>()
        } catch (e: org.springframework.web.client.HttpClientErrorException.NotFound) { throw ClienteNaoEncontradoException() }
        AcessoLinkCadastral.exigir(cliente, auth)
        return cliente
    }

    @ExceptionHandler(LinkNaoPermitidoException::class)
    fun onLinkNaoPermitido(e: LinkNaoPermitidoException) = ResponseEntity.status(HttpStatus.FORBIDDEN).body(mapOf("mensagem" to e.message))

    @ExceptionHandler(ClienteNaoEncontradoException::class)
    fun onClienteNaoEncontrado(e: ClienteNaoEncontradoException) = ResponseEntity.status(HttpStatus.NOT_FOUND).body(mapOf("mensagem" to e.message))

    @PostMapping("")
    fun salvar(@RequestBody bp : Cliente): BusinessPartner {
        return service.save(bp.getBusinessPartner()).tryGetValue()
    }

    @PostMapping("save")
    fun save(@RequestBody bp : Cliente): BusinessPartner {
        return salvar(bp)
    }

    /**
     * Cadastro de cliente pela tela (botao Novo parceiro). O POST "" continua sendo o da
     * integracao do forca de vendas, sem essas travas: URL propria tambem deixa a permissao
     * desta tela separada nas regras de acesso.
     */
    @PostMapping("novo")
    fun novo(@RequestBody cliente : Cliente, auth : Authentication): BusinessPartner {
        if(cliente.nome.isBlank())
            throw Exception("Informe o nome do parceiro")
        val documento = CpfCnpj(cliente.cpfCnpj)
        if(!documento.isCpf() && !documento.isCnpj())
            throw Exception("CPF/CNPJ invalido: informe 11 digitos (CPF) ou 14 (CNPJ)")
        service.cardCodeDoCpfCnpj(cliente.cpfCnpj)?.let {
            throw Exception("Ja existe o parceiro $it com o CPF/CNPJ ${documento.getWithMask()}")
        }
        val formas = cliente.formasPagamento.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if(formas.isEmpty())
            throw Exception("Selecione ao menos uma forma de pagamento")
        //o SAP exige o tipo de logradouro (CRD1.AddrType = TypeOfAddress no Service Layer) em todo
        //endereco; sem ele a TransactionNotification recusa com "(4) Tipo de Logradouro..."
        val entrega = cliente.endereco ?: throw Exception("Informe o endereco de entrega")
        if(entrega.tipoEndereco.isBlank())
            throw Exception("Informe o tipo de logradouro do endereco de entrega")
        if(cliente.enderecoCobranca?.tipoEndereco?.isBlank() == true)
            throw Exception("Informe o tipo de logradouro do endereco de cobranca")
        //forma fora do portal (U_envia_forca) seria vinculada mas nunca apareceria na tela de venda
        val liberadas = formaPagamentoService.liberadas().mapNotNull { it.payMethCod }.toSet()
        val naoLiberadas = formas.filter { it !in liberadas }
        if(naoLiberadas.isNotEmpty())
            throw Exception("Forma de pagamento nao liberada para o portal: ${naoLiberadas.joinToString(", ")}")
        //Sem vendedor escolhido, fica o de quem cadastrou - mas so se o login for de vendedor: o id
        //de quem nao e vendedor e o codigo de funcionario (KeycloakUserMapper), e usa-lo como SlpCode
        //gravaria o cliente com o vendedor errado. Nesse caso fica sem vendedor (-1, o padrao do
        //Cliente) - a tela avisa antes, porque a busca de parceiro dos vendedores filtra pelo vendedor.
        if(cliente.idVendedor.isNullOrBlank())
            cliente.idVendedor = if(auth is User && auth.origin == UserOriginEnum.SalePerson) auth.id else null
        val parceiro = cliente.getBusinessPartner().also { bp ->
            if(filiaisNovoParceiro.isNotEmpty())
                bp.bpBranchAssignment = filiaisNovoParceiro.distinct().map { filial ->
                    BPBranchAssignment().also {
                        it.bplid = filial.toString()
                        it.DisabledForBP = Cancelled.tNO
                    }
                }
        }
        return service.save(parceiro).tryGetValue()
    }

    @PutMapping("{cardCode}")
    fun update(@RequestBody bp : Cliente, @PathVariable cardCode : String) {
        //TODO fazer update endereco?
        service.update(bp.getUpdateBusinessPartner(cardCode),"'$cardCode'")
    }

    @GetMapping("/cpf-cnpj")
    @PostAuthorize("@authz.acessoCliente(#root)")
    fun getBy(auth : Authentication,
              @RequestParam(name = "type", defaultValue = "cCustomer") tipo : BusinessPartnerType
    ): ResponseEntity<BusinessPartner> {
        return if(auth is User)
            ResponseEntity.ok(service.getByCpfCnpj(auth.id,tipo))
        else
            ResponseEntity.noContent().build()

    }

    @GetMapping("/cpf-cnpj/contact/{cpfCnpj}")
    fun contact(@PathVariable cpfCnpj : String, @RequestParam(name = "type", defaultValue = "C") tipo : BusinessPartnerType): List<ContactOpaque> {
        return service.getByCpfCnpj(cpfCnpj,tipo).getContactOpaque()
    }

    @GetMapping("/cientes")
    fun get(auth: Authentication,
            @RequestParam(required = false) cardCode: String?,
            @RequestParam(required = false) cardName: String?,
            @RequestParam(required = false) cpfCnpj: String?,
            @RequestParam(required = false) salesPersonCode: Int?,
            page: Pageable): ResponseEntity<Page<BusinessPartner>> {
        if (auth !is User)
            return ResponseEntity.noContent().build()

        val entidades = mutableListOf(
            Entidade("BusinessPartners",listOf("CardCode","CardName","SalesPersonCode","Phone1","Phone2","CardType","Valid","CreditLimit")),
        )
        val filter = Filter(listOf(
            Predicate("BusinessPartners/CardType", "C", Condicao.EQUAL),
            Predicate("BusinessPartners/Valid", YesNo.tYES, Condicao.EQUAL)
        ))

        if(!auth.isListAllBusinessPartner()){
            filter.add(Predicate("BusinessPartners/SalesPersonCode", auth.codigoDoRecorte(), Condicao.EQUAL))
        } else if(salesPersonCode != null) {
            filter.add(Predicate("BusinessPartners/SalesPersonCode", salesPersonCode, Condicao.EQUAL))
        }
        if (!cardName?.trim().isNullOrEmpty()) {
            filter.add(Predicate("BusinessPartners/CardName", cardName.trim(), Condicao.CONTAINS))
        }
        if (!cardCode?.trim().isNullOrEmpty()) {
            filter.add(Predicate("BusinessPartners/CardCode", cardCode.trim(), Condicao.EQUAL))
        }
        return if (!cpfCnpj?.trim().isNullOrEmpty()) {
            entidades.add(Entidade("BusinessPartners/BPFiscalTaxIDCollection",listOf("TaxId4","TaxId0","BPCode")))

            filter.add(Predicate("BusinessPartners/CardCode", "BusinessPartners/BPFiscalTaxIDCollection/BPCode", Condicao.EQUAL,true))
            val cpfCnpjObj = CpfCnpj(cpfCnpj)
            if(cpfCnpjObj.isCnpj())
                filter.add(Predicate("BusinessPartners/BPFiscalTaxIDCollection/TaxId0", cpfCnpjObj.toString(), Condicao.EQUAL))
            else
                filter.add(Predicate("BusinessPartners/BPFiscalTaxIDCollection/TaxId4", cpfCnpjObj.toString(), Condicao.EQUAL))
            val resultado = service.crossJoin(entidades, filter, OrderBy(),page)
                    .tryGetPageValues<BusinessPartnerCrossJoin>(page).map {
                        if(it.BPFiscalTaxIDCollection != null)
                            it.BusinessPartners.setBPFiscalTaxIDCollection(listOf(it.BPFiscalTaxIDCollection!!))
                        it.BusinessPartners
                    }
            ResponseEntity.ok(enriqueceListagem(resultado))
        }else{
            val resultado = service.get(
                filter.withStripPrefix("BusinessPartners/"),
                OrderBy(mapOf("CardName" to Order.ASC)),
                page
            ).tryGetPageValues<BusinessPartner>(page)
            return ResponseEntity.ok(enriqueceListagem(resultado))
        }
    }

    private fun enriqueceListagem(page: Page<BusinessPartner>): Page<BusinessPartner> {
        val fiscais = buscaFiscais(page.content)
        val vendedores = page.content
            .mapNotNull { it.salesPersonCode }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.let {
                salesPersonsService.get(Filter(Predicate("SalesEmployeeCode", it, Condicao.IN)))
                    .tryGetValues<br.andrew.sap.model.sap.cadastro.SalePerson>()
                    .associateBy { vendedor -> vendedor.SalesEmployeeCode }
            } ?: emptyMap<Int, br.andrew.sap.model.sap.cadastro.SalePerson>()

        page.content.forEach { parceiro ->
            if(parceiro.TaxId0.isNullOrBlank() && parceiro.TaxId4.isNullOrBlank()){
                val fiscal = parceiro.getBPFiscalTaxIDCollection()?.firstOrNull()
                    ?: parceiro.cardCode?.let { fiscais[it] }
                    ?: runCatching {
                        service.getById("'${parceiro.cardCode}'")
                            .tryGetValue<BusinessPartner>()
                            .getBPFiscalTaxIDCollection()
                            ?.firstOrNull()
                    }.getOrNull()
                parceiro.TaxId0 = fiscal?.TaxId0
                parceiro.TaxId4 = fiscal?.TaxId4
            }
            parceiro.CreditLine = parceiro.CreditLine ?: parceiro.CreditLimit
            parceiro.salesEmployeeName = parceiro.salesPersonCode?.let { vendedores[it]?.SalesEmployeeName }
        }
        return page
    }

    private fun buscaFiscais(parceiros: List<BusinessPartner>): Map<String, BPFiscalTaxID> {
        val codigos = parceiros.mapNotNull { it.cardCode }.distinct()
        if(codigos.isEmpty())
            return emptyMap()

        return runCatching<Map<String, BPFiscalTaxID>> {
            val entidades = listOf(
                Entidade("BusinessPartners", listOf("CardCode")),
                Entidade("BusinessPartners/BPFiscalTaxIDCollection", listOf("TaxId4", "TaxId0", "BPCode"))
            )
            val filter = Filter(listOf(
                Predicate("BusinessPartners/CardCode", "BusinessPartners/BPFiscalTaxIDCollection/BPCode", Condicao.EQUAL, true),
                Predicate("BusinessPartners/CardCode", codigos, Condicao.IN)
            ))

            service.crossJoin(entidades, filter, OrderBy(), Pageable.ofSize(codigos.size * 2))
                .tryGetValues<BusinessPartnerCrossJoin>()
                .mapNotNull { it.BPFiscalTaxIDCollection }
                .filter { !it.TaxId0.isNullOrBlank() || !it.TaxId4.isNullOrBlank() }
                .distinctBy { it.TaxId0 ?: it.TaxId4 }
                .associateBy { it.BPCode ?: "" }
                .filterKeys { it.isNotBlank() }
        }.getOrElse { emptyMap() }
    }

    @GetMapping("pedido-venda-parceiro")
    fun get(auth : Authentication,
            @RequestParam CardCode: String,
            @RequestParam(required = false) status: DocumentStatus?,
            @RequestParam(required = false) docNum: Int?,
            @RequestParam(required = false) dataInicial: String?,
            @RequestParam(required = false) dataFinal: String?,
            @RequestParam(required = false) salesPersonCode: Int?,
            page: Pageable): ResponseEntity<Page<OrderSales>> {
        if(!(auth is User))
            return ResponseEntity.noContent().build()
        val documentos = orderService
            .get(
                filtroDocumentosParceiro(CardCode, status, docNum, dataInicial, dataFinal, salesPersonCode),
                OrderBy(mapOf("DocDate" to Order.DESC, "DocEntry" to Order.DESC)),
                page
            )
            .tryGetPageValues<OrderSales>(page)
        return ResponseEntity.ok(enriqueceVendedores(documentos))
    }

    @GetMapping("cotacoes-parceiro")
    fun getCotacoes(auth : Authentication,
                    @RequestParam CardCode: String,
                    @RequestParam(required = false) status: DocumentStatus?,
                    @RequestParam(required = false) docNum: Int?,
                    @RequestParam(required = false) dataInicial: String?,
                    @RequestParam(required = false) dataFinal: String?,
                    @RequestParam(required = false) salesPersonCode: Int?,
                    page: Pageable): ResponseEntity<Page<OrderSales>> {
        if(!(auth is User))
            return ResponseEntity.noContent().build()
        val documentos = quotationsService
            .get(
                filtroDocumentosParceiro(CardCode, status, docNum, dataInicial, dataFinal, salesPersonCode),
                OrderBy(mapOf("DocDate" to Order.DESC, "DocEntry" to Order.DESC)),
                page
            )
            .tryGetPageValues<OrderSales>(page)
        return ResponseEntity.ok(enriqueceVendedores(documentos))
    }

    private fun filtroDocumentosParceiro(cardCode: String,
                                         status: DocumentStatus?,
                                         docNum: Int?,
                                         dataInicial: String?,
                                         dataFinal: String?,
                                         salesPersonCode: Int?): Filter {
        return Filter(
            Predicate("CardCode", cardCode, Condicao.EQUAL),
            Predicate(Cancelled.tNO, Condicao.EQUAL),
        ).also {
            if(status != null)
                it.add(Predicate("DocumentStatus", status.typeName, Condicao.EQUAL))
            if(docNum != null)
                it.add(Predicate("DocNum", docNum, Condicao.EQUAL))
            if(!dataInicial.isNullOrBlank())
                it.add(Predicate("DocDate", dataInicial, Condicao.GREAT_EQUAL))
            if(!dataFinal.isNullOrBlank())
                it.add(Predicate("DocDate", dataFinal, Condicao.LESS_EQUAL))
            if(salesPersonCode != null)
                it.add(Predicate("SalesPersonCode", salesPersonCode, Condicao.EQUAL))
        }
    }

    private fun <T : Document> enriqueceVendedores(page: Page<T>): Page<T> {
        val vendedores = page.content
            .map { it.salesPersonCode }
            .filter { it != -1 }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.let {
                salesPersonsService.get(Filter(Predicate("SalesEmployeeCode", it, Condicao.IN)))
                    .tryGetValues<br.andrew.sap.model.sap.cadastro.SalePerson>()
                    .associateBy { vendedor -> vendedor.SalesEmployeeCode }
            } ?: emptyMap()
        page.content.forEach { documento ->
            documento.salesEmployeeName = vendedores[documento.salesPersonCode]?.SalesEmployeeName
        }
        return page
    }

    @GetMapping("/cpf-cnpj/teste/{cpfCnpj}")
    fun teste(@PathVariable cpfCnpj : String, @RequestParam(name = "type", defaultValue = "C") tipo : BusinessPartnerType): List<ContactOpaque> {
        return service.getByCpfCnpj(cpfCnpj,tipo).getContactOpaque()
    }

    @GetMapping("contas-receber")
    fun getContasReceberByCliente(@RequestParam("CardCode") cardCode: String): ResponseEntity<NextLink<ContasReceberDto>> {
          val result = service.getContasReceberByCardCode(cardCode)
          return ResponseEntity.ok(result)
      }

    @PostMapping("/contas-receber/nextlink")
    fun nextLinkContasReceber(@RequestBody link: String, auth: Authentication): ResponseEntity<NextLink<ContasReceberDto>> {
        val result = service.proximaPaginaContasReceber(link)
        return ResponseEntity.ok(result)
    }

}
