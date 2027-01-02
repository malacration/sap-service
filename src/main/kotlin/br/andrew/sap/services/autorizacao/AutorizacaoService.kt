package br.andrew.sap.services.autorizacao

import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.abstracts.nadaEnviado
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.Quotation
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sistema.StatusAutorizacao
import br.andrew.sap.model.sistema.TipoDocumentoAutorizacao
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.services.rastreio.CamposPortal
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.rastreio.IdentidadePortalService
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import br.andrew.sap.model.exceptions.CreditException
import br.andrew.sap.model.exceptions.SapGenericException
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato
import br.andrew.sap.services.comercial.exigirSemTituloVencido
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.http.RequestEntity
import org.springframework.web.client.HttpClientErrorException
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate

//fila propria da aplicacao: um documento retido aqui nunca chega a ir pro SAP ate
//ser aprovado - na aprovacao, o payload guardado e reenviado pelo MESMO caminho de
//sempre (QuotationsService.save/OrdersService.save), o "fluxo direto"
@Service
class AutorizacaoService(
    env: SapEnvrioment,
    restTemplate: RestTemplate,
    authService: AuthService,
    val quotationsService: QuotationsService,
    val ordersService: OrdersService,
    val autorizadorService: AutorizadorService,
    private val sequencia: SequenciaAutorizacao,
) : EntitiesService<Autorizacao>(env, restTemplate, authService) {

    //mesmo mapper (com o KotlinModule configurado certo pros construtores de
    //Document/Quotation/OrderSales) que OData.tryGetValue ja usa pra desserializar
    //essas mesmas classes vindas do SAP - reaproveitado aqui pro round-trip do payload
    private val objectMapper = OData().mapper
    private val logger = org.slf4j.LoggerFactory.getLogger(AutorizacaoService::class.java)
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var travaContrato: br.andrew.sap.services.comercial.TravaContratoVendaFutura
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var odbc: OdbcClient
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var contratos: ContratoVendaFuturaService
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var saldoContrato: SaldoContratoVendaFuturaService
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var bloqueioDecisao: BloqueioDecisaoContrato
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var descontoNoCabecalho: br.andrew.sap.services.documents.DescontoNoCabecalho
    internal var carencia: Duration = Duration.ofMinutes(2)

    /** Venda retida por desconto acima da comissao grava o @LIB_DESCONTO antes do reenvio. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var aprovacaoDesconto: AprovacaoDescontoService? = null

    /** Rastreio: quem pediu a venda retida vira o criador do documento na aprovacao (CarimboPortal). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var identidade: IdentidadePortalService? = null

    private fun criadorDoPayload(payload: String): IdentidadePortal? = try {
        identidade?.criadorDe(objectMapper.readValue(payload, CamposPortal::class.java))
    } catch (e: Exception) {
        logger.warn("Autorizacao: solicitante do rastreio nao lido do payload: {}", e.message)
        null
    }

    private fun <T : Document> preparar(autorizacao: Autorizacao, documento: T, tipoDoc: String, usuario: String): T =
        aprovacaoDesconto?.preparar(autorizacao, documento, tipoDoc, usuario) ?: documento

    override fun path() = "/b1s/v1/autorizacao"

    fun getTodas(): List<Autorizacao> {
        return getAll(Autorizacao::class.java)
    }

    fun getPendentes(): List<Autorizacao> =
        getAll(Autorizacao::class.java, Filter(Predicate("U_status", StatusAutorizacao.PENDENTE, Condicao.EQUAL)))

    fun get(id: Int): Autorizacao {
        return getById(id).tryGetValue()
    }

    /**
     * Retem o documento para aprovacao. Motivo sem autorizador cadastrado NAO retem: o documento
     * ficaria pendente sem ninguem que pudesse decidir. Falha com a explicacao e o documento
     * nao e criado - quem vende sabe o motivo e quem administra sabe o que cadastrar.
     */
    fun criar(
        tipoDocumento: String,
        motivo: String,
        documento: Document,
        solicitante: String,
        offlineId: String? = null
    ): Autorizacao {
        if (autorizadorService.getTodos().none { it.U_motivo == motivo })
            throw Exception("Este documento precisa de autorização pelo motivo $motivo, mas não há " +
                "nenhum autorizador cadastrado para esse motivo. Peça ao administrador para cadastrar " +
                "um autorizador ou desligar a regra nas filiais.")

        val autorizacao = Autorizacao(
            U_tipoDocumento = tipoDocumento,
            U_motivo = motivo,
            U_cardCode = documento.CardCode,
            U_payload = CarimboPortal.guardarCriador(objectMapper.writeValueAsString(documento), CarimboPortal.atual()),
        ).also {
            it.U_cardName = documento.cardName
            it.U_valor = documento.total()
            it.U_solicitante = solicitante
            it.U_offline_id = offlineId
            //@AUTORIZACAO e bott_MasterData: o service layer recusa POST sem codigo
            //("Enter valid code [@AUTORIZACAO.Code]") mesmo com ManageSeries no UDO
            it.Code = proximoCodigo()
            it.Name = it.Code.toString()
        }
        return save(autorizacao).tryGetValue()
    }

    //Redis (ou contador local) semeado com o maior Code do SAP no startup - ver SequenciaAutorizacao
    fun proximoCodigo(): Int = sequencia.proximo(::maiorCodigoNoSap)

    /**
     * Le so o Code ($select): a lista inteira traz o U_payload (o documento serializado) de cada
     * autorizacao ja feita. Ordenar pelo SAP nao serve: o Code e texto e "9" viria antes de "10".
     */
    fun maiorCodigoNoSap(): Int {
        var odata = codigos()
        val existentes = odata.tryGetValues<CodigoAutorizacao>().toMutableList()
        while (odata.hasNext()) {
            odata = next(odata)
            existentes.addAll(odata.tryGetValues<CodigoAutorizacao>())
        }
        return existentes.mapNotNull { it.Code?.toIntOrNull() }.maxOrNull() ?: 0
    }

    //aberto para o teste: busca so a coluna Code de todas as autorizacoes
    internal fun codigos(): OData =
        exchangeWithValidSession(OData::class.java) { session ->
            RequestEntity
                .get(env.host + path() + "?\$select=Code")
                .header("cookie", session.cookieHeader())
                .build()
        }.body ?: OData()

    /**
     * Repetir a aprovacao nao cria outro documento. Antes de gravar, a autorizacao guarda no SAP o ultimo documento que existia
     * ([Autorizacao.U_tentativa]); se o resultado se perder, a repeticao procura o documento entre os criados depois dele. So quando
     * nao aparece, passada a [carencia] (o SAP ainda pode estar gravando), a venda e enviada de novo.
     */
    fun aprovar(id: Int, usuario: String): Autorizacao = travaContrato.executarAutorizacao(id) { verificar ->
        val contrato = contratoDoPayload(get(id).U_payload)
        if (contrato == null) aprovarSobTrava(id, usuario, null, verificar)
        else travaContrato.executar(contrato) { verificarContrato ->
            aprovarSobTrava(id, usuario, contrato) { verificar(); verificarContrato() }
        }
    }

    private fun contratoDoPayload(payload: String): Int? {
        val objeto = objectMapper.readTree(payload) ?: throw IllegalStateException("Autorizacao sem payload valido")
        check(objeto.isObject) { "Autorizacao com payload invalido" }
        val valor = objeto.get("U_venda_futura") ?: return null
        if (valor.isNull) return null
        return (valor.asText().toIntOrNull() ?: throw IllegalStateException("Contrato invalido na autorizacao"))
            .takeIf { it > 0 }
    }

    private fun aprovarSobTrava(id: Int, usuario: String, contrato: Int?, verificar: () -> Unit): Autorizacao {
        val autorizacao = get(id)
        check(contratoDoPayload(autorizacao.U_payload) == contrato) { "O contrato da autorizacao mudou; atualize antes de aprovar" }
        // o segundo clique de quem aprovou recebe a aprovacao que ja foi feita
        if (autorizacao.U_status == StatusAutorizacao.APROVADO && autorizacao.U_autorizador == usuario) return autorizacao
        exigirPendente(autorizacao)

        val documentoCriado = documentoDaTentativa(autorizacao, contrato) ?: run {
            val lido = contrato?.let {
                val linhas = objectMapper.readTree(autorizacao.U_payload).get("DocumentLines")?.toList().orEmpty()
                exigirVendaPermitida(it, linhas.map { l -> l.get("ItemCode")?.asText() to l.get("Quantity")?.asText() }, aprovando = true)
            }
            criarDocumento(autorizacao, usuario, verificar) { lido?.let { reabrirContrato(it, verificar) } }
        }
        // o documento ja existe: a autorizacao sai de PENDENTE antes de qualquer passo que possa falhar
        autorizacao.U_status = StatusAutorizacao.APROVADO
        autorizacao.U_autorizador = usuario
        autorizacao.U_docEntryCriado = documentoCriado.docEntry
        update(autorizacao, "'$id'")
        val liberacaoDesconto = documentoCriado.U_lib_desconto?.let { it to tipoDesconto(autorizacao) }

        // liga o @LIB_DESCONTO ao documento criado (uso unico, conferido pela TN da venda). Falha aqui nao
        // desfaz nada: a liberacao fica ATIVA e sem documento, e a TN aceita so um documento nessa janela.
        liberacaoDesconto?.let { (codigo, tipo) ->
            runCatching { aprovacaoDesconto?.vincular(codigo, tipo, documentoCriado) }.onFailure {
                logger.error("Autorizacao {}: documento {} criado, mas a liberacao de desconto {} nao foi ligada a ele; ligue no SAP",
                    id, documentoCriado.docEntry, codigo, it)
            }
        }
        return get(id)
    }

    /**
     * As conferencias da retirada: decisao pendente, contrato ativo, titulo vencido e saldo de cada item ([linhas]: produto e
     * quantidade). Valem na aprovacao, porque o contrato pode ter mudado desde o pedido, e nas rotas gerais de cotacao, pedido e envio
     * offline com U_venda_futura, que nao precisam vir da tela Retirar (decisao do usuario de 2026-12-28). Sob a trava do contrato.
     * Nao grava nada: quem vai criar o documento passa o contrato devolvido a [reabrirContrato].
     */
    fun exigirVendaPermitida(id: Int, linhas: List<Pair<String?, String?>>, aprovando: Boolean = false): Contrato {
        val vendido = linhas.filter { !it.first.isNullOrBlank() }.groupBy({ it.first!! }) { (item, quantidade) ->
            quantidade?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
                ?: throw SituacaoRecusadaException("A quantidade de $item precisa ser maior que zero.")
        }.mapValues { (_, q) -> q.reduce { a, b -> a + b } }
        val contrato = contratos.getById(id).tryGetValue<Contrato>()
        bloqueioDecisao.exigirLiberado(id)
        saldoContrato.exigirNaoEncerrado(contrato)
        contratos.exigirSemTituloVencido(contrato)
        saldoContrato.exigirSaldo(id, vendido, aprovando)
        return contrato
    }

    /** Sob a mesma trava de [exigirVendaPermitida], imediatamente antes de gravar a cotacao ou o pedido. */
    fun reabrirContrato(contrato: Contrato, verificar: () -> Unit) = saldoContrato.reabrirSeNecessario(contrato, verificar)

    private fun criarDocumento(autorizacao: Autorizacao, usuario: String, verificar: () -> Unit, reabrir: () -> Unit): Document {
        val cotacao = autorizacao.U_tipoDocumento == TipoDocumentoAutorizacao.COTACAO
        val payload = objectMapper.readValue(autorizacao.U_payload, if (cotacao) Quotation::class.java else OrderSales::class.java)
        descontoNoCabecalho.recusarNaAprovacao(payload)
        val documento = preparar(autorizacao, payload, tipoDesconto(autorizacao), usuario)
        val base = ultimoDocumento(cotacao)
        val liberacao = documento.U_lib_desconto.orEmpty()
        // antes de anotar a tentativa: se a reabertura falhar, nenhum documento foi enviado
        reabrir()
        verificar()
        anotarTentativa(autorizacao, "$base|${OffsetDateTime.now()}|$liberacao")
        // criador = quem pediu; o aprovador (usuario logado) fica como ultimo a alterar
        val criado = try {
            CarimboPortal.comCriador(criadorDoPayload(autorizacao.U_payload)) {
                (if (documento is Quotation) quotationsService.save(documento) else ordersService.save(documento as OrderSales))
                    .tryGetValue<Document>()
            }
        } catch (e: Exception) {
            if (e is CreditException || e is SapGenericException || e is HttpClientErrorException) {
                // recusado: nada foi gravado, a proxima aprovacao comeca do zero. Rascunho: a repeticao criaria outro
                runCatching { anotarTentativa(autorizacao, if (e is CreditException) "$base|$RASCUNHO|$liberacao" else SEM_TENTATIVA) }
                    .onFailure { logger.error("Autorizacao {}: recusa do SAP nao anotada", autorizacao.Code, it) }
                throw e
            }
            if (nadaEnviado(e)) {
                runCatching { anotarTentativa(autorizacao, SEM_TENTATIVA) }
                    .onFailure { logger.error("Autorizacao {}: falta de conexao com o SAP nao anotada", autorizacao.Code, it) }
                throw SapIndisponivelException(e)
            }
            logger.error("Autorizacao {}: nao se sabe se o documento foi criado", autorizacao.Code, e)
            throw AprovacaoIncertaException(e)
        }
        // o campo nao e lido da resposta do SAP (Document.U_lib_desconto)
        return criado.also { it.U_lib_desconto = documento.U_lib_desconto }
    }

    private fun anotarTentativa(autorizacao: Autorizacao, valor: String) {
        autorizacao.U_tentativa = valor
        update(autorizacao, "'${autorizacao.Code}'")
    }

    /** O documento que uma aprovacao anterior criou sem que a resposta chegasse; nulo = nao houve ou nao criou. */
    private fun documentoDaTentativa(autorizacao: Autorizacao, contrato: Int?): Document? {
        val (base, quando, liberacao) = autorizacao.U_tentativa?.split('|')?.takeIf { it.size == 3 } ?: return null
        val cotacao = autorizacao.U_tipoDocumento == TipoDocumentoAutorizacao.COTACAO
        val pedidas = quantidades(objectMapper.readValue(autorizacao.U_payload, Document::class.java).DocumentLines
            .map { it.ItemCode.toString() to it.Quantity.toBigDecimal() })
        val criado = odbc.consultar(SqlResource.carregar(if (cotacao) "odbc/autorizacao-cotacoes-depois.sql" else "odbc/autorizacao-pedidos-depois.sql"),
            mapOf("cliente" to autorizacao.U_cardCode, "contrato" to (contrato ?: 0), "antes" to base.toInt()), 5000).rows
            .groupBy { it["DocEntry"].toString().toBigDecimal().intValueExact() }.entries
            .firstOrNull { (_, linhas) -> mesmas(quantidades(linhas.map { it["Item"].toString() to it["Quantidade"].toString().toBigDecimal() }), pedidas) }
        if (criado != null)
            return (if (cotacao) quotationsService.getById(criado.key) else ordersService.getById(criado.key)).tryGetValue<Document>()
                .also { it.U_lib_desconto = liberacao.ifEmpty { null } }
        if (quando == RASCUNHO) throw AprovacaoNoRascunhoException()
        if (OffsetDateTime.parse(quando).plus(carencia).isAfter(OffsetDateTime.now())) throw AprovacaoIncertaException()
        return null
    }

    private fun quantidades(itens: List<Pair<String, BigDecimal>>): Map<String, BigDecimal> = itens.groupBy({ it.first }, { it.second })
        .mapValues { (_, q) -> q.fold(BigDecimal.ZERO, BigDecimal::add) }

    /** O SAP arredonda as casas da quantidade. */
    private fun mesmas(a: Map<String, BigDecimal>, b: Map<String, BigDecimal>) =
        a.keys == b.keys && a.all { (item, q) -> (q - b.getValue(item)).abs() < FOLGA }

    private fun ultimoDocumento(cotacao: Boolean): Int =
        odbc.consultar(SqlResource.carregar("odbc/autorizacao-base.sql"), emptyMap(), 1).rows.single()[if (cotacao) "Cotacao" else "Pedido"]
            .toString().toBigDecimal().intValueExact()

    private fun tipoDesconto(autorizacao: Autorizacao): String = when (autorizacao.U_tipoDocumento) {
        TipoDocumentoAutorizacao.COTACAO -> "COTACAO"
        TipoDocumentoAutorizacao.PEDIDO_VENDA -> "PEDIDO"
        else -> throw Exception("Tipo de documento desconhecido: ${autorizacao.U_tipoDocumento}")
    }

    private fun exigirPendente(autorizacao: Autorizacao) {
        if (autorizacao.U_status != StatusAutorizacao.PENDENTE)
            throw SituacaoRecusadaException("Esta autorização já foi decidida (situação atual: ${autorizacao.U_status}).")
    }

    fun rejeitar(id: Int, usuario: String, observacao: String?): Autorizacao = travaContrato.executarAutorizacao(id) { verificar ->
        val autorizacao = get(id)
        exigirPendente(autorizacao)
        // com o rascunho guardado no SAP quem decide e uma pessoa; sem ele, rejeitar deixaria valendo um documento ja criado
        val contrato = contratoDoPayload(autorizacao.U_payload)
        val criado = try { documentoDaTentativa(autorizacao, contrato) } catch (e: AprovacaoNoRascunhoException) { null }
        if (criado != null) throw SituacaoRecusadaException("Uma aprovação anterior já criou o documento ${criado.docNum}. " +
            "Aprove novamente para concluir ou cancele o documento no SAP antes de rejeitar.")
        verificar()

        autorizacao.U_status = StatusAutorizacao.REJEITADO
        autorizacao.U_autorizador = usuario
        autorizacao.U_observacao = observacao
        try {
            update(autorizacao, "'$id'")
        } finally {
            // o saldo do contrato mostra o que aguarda autorizacao; a aprovacao ja anota ao soltar a trava do contrato
            contrato?.let(travaContrato::marcarAlterado)
        }
        get(id)
    }

    companion object {
        /** Marca da tentativa: o documento ficou como rascunho no SAP, a espera de aprovacao de credito. */
        private const val RASCUNHO = "RASCUNHO"
        // texto vazio nao iria no PATCH e o valor antigo ficaria
        private const val SEM_TENTATIVA = "-"
        private val FOLGA = BigDecimal("0.01")
    }
}

/** Nao se sabe se o documento da autorizacao foi criado. */
class AprovacaoIncertaException(cause: Throwable? = null) : RuntimeException("Não foi possível confirmar se o documento foi criado no SAP. " +
    "Tente novamente em alguns minutos: se ele já existir, será aproveitado.", cause)

/** O SAP guardou o documento como rascunho para a aprovacao de credito: repetir nao adianta, alguem precisa decidir o rascunho. */
class AprovacaoNoRascunhoException : RuntimeException("O documento desta autorização está como rascunho no SAP, aguardando a aprovação de crédito. " +
    "Decida o rascunho no SAP: se ele for aprovado, aprove esta autorização de novo para concluir; se for recusado, rejeite esta autorização.")

@JsonIgnoreProperties(ignoreUnknown = true)
class CodigoAutorizacao(@JsonProperty("Code") val Code: String? = null)
