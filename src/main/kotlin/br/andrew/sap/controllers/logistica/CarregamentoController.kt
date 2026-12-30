package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.exceptions.SapGenericException
import br.andrew.sap.model.logistica.LogisticaPayload
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.BatchesGroupByItemCode
import br.andrew.sap.model.logistica.Carregamento
import br.andrew.sap.model.logistica.CarregamentoDto
import br.andrew.sap.model.logistica.CarregamentoLinha
import br.andrew.sap.model.logistica.RetiradaFatura
import br.andrew.sap.model.logistica.PedidoUpdate
import br.andrew.sap.model.logistica.PedidoUpdateLine
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.*
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchItem
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.DeliveryService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.pricing.ComissaoService
import br.andrew.sap.services.stock.ItemsService
import org.springframework.beans.factory.annotation.Value
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import org.springframework.web.client.HttpClientErrorException
import java.math.BigDecimal
import java.time.Duration
import java.util.Date
import java.util.UUID
import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.abstracts.nadaEnviado
import br.andrew.sap.services.logistica.CancelamentoRecusadoException
import br.andrew.sap.services.logistica.CarregamentoBoletoService
import br.andrew.sap.services.documents.CalculoRecusadoException
import br.andrew.sap.services.documents.DescontoNoCabecalhoException
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.ConflitoDeVersaoException
import br.andrew.sap.services.logistica.FreteCobrado
import br.andrew.sap.services.logistica.LeituraNota
import br.andrew.sap.services.logistica.PixPagoDoPedido
import br.andrew.sap.services.logistica.PlanoDeGeracao
import br.andrew.sap.services.logistica.ResultadoBoleto
import br.andrew.sap.services.logistica.SincronizacaoNotas
import br.andrew.sap.services.logistica.SituacaoBoleto
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw

@RestController
@RequestMapping("carregamento")
class CarregamentoController(val carregamentoServico: CarregamentoService,
                             val itemService : ItemsService,
                             val invoiceService: InvoiceService,
                             val deliveryService: DeliveryService,
                             val pedidoVendaService : OrdersService,
                             val batchService : BatchService,
                             val comissaoService: ComissaoService,
                             val telegramService : TelegramRequestService,
                             val applicationEventPublisher: ApplicationEventPublisher,
                             val sqlQueriesService: SqlQueriesService,
                             val boletoService: CarregamentoBoletoService,
                             @Value("\${carregamento.copiar-anexo:true}") val copiarAnexo: Boolean) {

    val logger = LoggerFactory.getLogger(CarregamentoController::class.java)

    /** Historico do contrato de venda futura (NOTA_EMITIDA). Opcional so para os testes que montam o controller na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: br.andrew.sap.services.rastreio.HistoricoContratoService? = null

    /** Calcula o ICMS desonerado dos pedidos pendentes antes da nota. Opcional so para os testes que montam o controller na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var desonerado: br.andrew.sap.services.documents.CalculoDesoneradoPedido? = null

    /** Opcional so para os testes que montam o controller na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var pixAntesDeFaturar: br.andrew.sap.services.uzzipay.PixAntesDeFaturar? = null

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var travaCarregamento: TravaContratoVendaFutura

    @ExceptionHandler(ContratoOcupadoException::class)
    fun carregamentoOcupado(e: ContratoOcupadoException): ResponseEntity<Any> =
        ResponseEntity.status(409).body(mapOf("mensagem" to e.message))

    @ExceptionHandler(OperacaoIncertaException::class)
    fun envioNaoConfirmado(e: OperacaoIncertaException): ResponseEntity<Any> =
        ResponseEntity.status(409).body(mapOf("mensagem" to e.message, "codigo" to e.codigo))

    @ExceptionHandler(SapIndisponivelException::class)
    fun semConexaoComSap(e: SapIndisponivelException): ResponseEntity<Any> =
        ResponseEntity.status(503).body(mapOf("mensagem" to e.message, "codigo" to e.codigo))

    /** Depois de uma resposta perdida, quanto o SAP ainda pode levar para mostrar o que gravou. */
    internal var carenciaEnvio: Duration = Duration.ofMinutes(2)

    /*
     * carregamento.copiar-anexo=false: nota e entrega saem sem anexo. O Service Layer copia sozinho o
     * anexo do documento base (pedido/NF de venda futura) e recusa com 131-102 quando nao tem o mount
     * Linux da pasta de anexos (HOMOLOG2). Null ou campo ausente nao evitam a copia; -1 evita
     * (conferido no HOMOLOG2 em 2026-10-27).
     */
    private val SEM_ANEXO = -1
    val objectMapper = JacksonMappers.kotlin()



    @GetMapping("")
    fun get(auth : Authentication,
            page : Pageable,
            @RequestParam(required = false) id: Int?,
            @RequestParam(required = false) status: String?,
            @RequestParam(required = false) createDateFrom: String?,
            @RequestParam(required = false) createDateTo: String?): ResponseEntity<Page<Carregamento>> {
        if(auth !is User)
            return ResponseEntity.noContent().build()

        val filter = Filter().also {
            if (id != null) {
                it.add(Predicate("DocEntry", id, Condicao.EQUAL))
            }
            if (!status.isNullOrBlank()) {
                it.add(Predicate("U_Status", status.trim(), Condicao.EQUAL))
            }
            if (!createDateFrom.isNullOrBlank()) {
                it.add(Predicate("CreateDate", createDateFrom.trim(), Condicao.GREAT_EQUAL))
            }
            if (!createDateTo.isNullOrBlank()) {
                it.add(Predicate("CreateDate", createDateTo.trim(), Condicao.LESS_EQUAL))
            }
        }

        val pageResult = carregamentoServico.get(filter,
            OrderBy(mapOf("CreateDate" to Order.DESC, "DocEntry" to Order.DESC)),
            page
        ).tryGetPageValues<Carregamento>(page)

        val pageEnriched = carregamentoServico.preencherTotais(pageResult)

        return ResponseEntity.ok(pageEnriched)
    }

    @GetMapping("/{id}")
    fun get(@PathVariable id : String, auth : Authentication): ResponseEntity<Carregamento> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        return ResponseEntity.ok(carregamentoServico.getById(id).tryGetValue<Carregamento>())
    }


    @GetMapping("all")
    fun getAll(auth : Authentication, page : Pageable): ResponseEntity<Page<Carregamento>> {
        val carregamento = carregamentoServico.get(Filter(),
            OrderBy(mapOf("CreateDate" to Order.DESC, "DocEntry" to Order.DESC)),
            page
        ).tryGetPageValues<Carregamento>(page)
        return ResponseEntity.ok(carregamento)
    }

    @PostMapping()
    fun save(@RequestBody dto: CarregamentoDto, auth: Authentication?): ResponseEntity<Any> =
        try {
            ResponseEntity.ok(salvarComTrava(dto, auth))
        } catch (e: RecusaDeNegocio) {
            ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))
        }

    private fun salvarComTrava(dto: CarregamentoDto, auth: Authentication?): Carregamento {
        val usuario = nomeUsuario(auth)
        //Edicao usa a mesma trava da geracao: um pedido vinculado enquanto as notas sao geradas
        //ficaria sem nota.
        val id = dto.ordemCarregamento.DocEntry ?: return salvarPedidos(dto, usuario)
        return travaCarregamento.executarCarregamento(id) { verificar ->
            salvarPedidos(dto, usuario, verificar)
        }
    }

    private fun salvarPedidos(dto: CarregamentoDto, usuario: String, verificarOrdem: () -> Unit = {}): Carregamento =
        travaCarregamento.executarVinculoPedidos(dto.pedidos) { verificarPedidos ->
            salvar(dto, usuario) { verificarOrdem(); verificarPedidos() }
        }

    private fun salvar(dto: CarregamentoDto, usuario: String, verificar: () -> Unit): Carregamento {
        //Retiradas de fatura so passam por salvarRetiradas, que valida saldo e substitui a colecao:
        //um PATCH comum faria MERGE e duplicaria linha.
        dto.ordemCarregamento.ORD_CRG_LINHACollection = null
        val isNewOrder = dto.ordemCarregamento.DocEntry == null
        val atual = if (isNewOrder) null
            else carregamentoServico.getById(dto.ordemCarregamento.DocEntry.toString()).tryGetValue<Carregamento>()
        //O formulario pode ter sido aberto antes de outra tela cancelar ou fechar a ordem: salvar a reabriria.
        if (atual != null && atual.U_Status in STATUS_FINAIS)
            throw RecusaDeNegocio("A ordem ${dto.ordemCarregamento.DocEntry} está com o status ${atual.U_Status} e não pode ser alterada. Recarregue a página.")
        //Ordem com nota emitida nao muda: um pedido incluido agora seria fechado sem nota pela
        //recuperacao de saveForAngular, e retirada nova nao teria entrega.
        if (!isNewOrder && notasConferidas(dto.ordemCarregamento.DocEntry!!).isNotEmpty())
            throw Exception("A ordem ${dto.ordemCarregamento.DocEntry} ja tem notas geradas e nao pode ser alterada.")
        //Edicao: se o vinculo dos pedidos falhar, as retiradas voltam a ser as de antes.
        val retiradasAntes = if (atual == null || dto.faturasReserva == null) null
            else atual.retiradasDeFatura().map { RetiradaFatura(it.U_docEntryFatura!!, it.U_baseLine!!, it.U_qtdRetirada!!) }
        dto.ordemCarregamento.ignorarCustoFrete()
        //O formulario nunca muda o custo: reenvia o valor do SAP para o PATCH da edicao nao perde-lo.
        atual?.U_custoFrete?.let { dto.ordemCarregamento.U_custoFrete = it }
        dto.ordemCarregamento.U_usuario = usuario
        //So vira "Criada"/"Alterada" no fim, depois de vincular os pedidos: se algo cair no meio, o historico nao
        //diz que deu certo.
        dto.ordemCarregamento.U_acao = (if (isNewOrder) "Criação" else "Alteração") + CarregamentoService.EM_ANDAMENTO
        //Tudo que le o SAP e pode recusar a edicao vem ANTES da primeira gravacao (cabecalho): se o sap-odbc falhar ou
        //um pedido nao puder sair da ordem, nada foi escrito.
        val vinculadosAtualmente = if (!isNewOrder)
            carregamentoServico.docEntryPedido(dto.ordemCarregamento.DocEntry!!).map { it.DocEntry }
        else
            emptyList()
        //A tela pode mandar o mesmo pedido mais de uma vez: ele e lido, gravado e citado na recusa uma vez so.
        val pedidosParaAdicionar = dto.pedidos.distinct().filter { it !in vinculadosAtualmente }
        val pedidosParaRemover = vinculadosAtualmente.filter { it !in dto.pedidos }
        //Uma consulta para todos os pedidos do salvar: linha com documento de destino o SAP nao deixa alterar.
        val comDestino = carregamentoServico.linhasComDestino((pedidosParaAdicionar + pedidosParaRemover).filterNotNull())
        val pedidosRemover = pedidosParaRemover.filterNotNull().map { pedidoVendaService.getById(it.toString()).tryGetValue<OrderSales>() }
        val naoLiberaveis = if (isNewOrder) emptyList()
            else CarregamentoService.pedidosNaoLiberaveis(pedidosRemover, dto.ordemCarregamento.DocEntry!!, comDestino)
        if (naoLiberaveis.isNotEmpty())
            throw RecusaDeNegocio("Pedido ${naoLiberaveis.joinToString(", ") { it.docNum ?: it.DocEntry.orEmpty() }} tem linha já faturada ou entregue no SAP e " +
                "não pode ser retirado da ordem. Use \"Importar notas e entregas do SAP\".")

        //Resto das leituras tambem antes da primeira gravacao: pedidos a vincular e saldo das retiradas.
        val pedidosAdicionar = pedidosParaAdicionar.map { pedidoVendaService.getById(it.toString()).tryGetValue<OrderSales>() }
        //A tela pode ter sido aberta antes de outra ordem ficar com o pedido: gravar o tiraria de la sem avisar.
        carregamentoServico.emOutraOrdemAtiva(pedidosAdicionar, dto.ordemCarregamento.DocEntry, comDestino).takeIf { it.isNotEmpty() }
            ?.let { throw RecusaDeNegocio(CarregamentoService.avisoEmOutraOrdem(it)) }
        //Pedido com produto faturado e outro aberto: qualquer alteracao o SAP recusa, e o lote inteiro cairia com ele.
        carregamentoServico.faturadosEmParte(pedidosAdicionar, comDestino).takeIf { it.isNotEmpty() }
            ?.let { throw RecusaDeNegocio(CarregamentoService.avisoVincularFaturado(it)) }
        CarregamentoService.comDescontoEFrete(pedidosAdicionar, comDestino).takeIf { it.isNotEmpty() }
            ?.let { throw RecusaDeNegocio(CarregamentoService.avisoDescontoEFrete(it)) }
        carregamentoServico.faturadosEmParte(pedidosRemover.filter { CarregamentoService.liberacaoDoPedido(it, dto.ordemCarregamento.DocEntry!!, comDestino) != null }, comDestino)
            .takeIf { it.isNotEmpty() }?.let { throw RecusaDeNegocio(CarregamentoService.avisoRetirarFaturado(it)) }
        //Retiradas antes de vincular pedido: se o saldo da NF nao bastar, nenhum pedido fica preso
        //numa ordem que falhou (a busca so traz pedido sem U_ORD_CARREGAMENTO).
        //Sem retirada antes nem depois nao ha o que gravar: o PATCH com replace-collections e dispensavel.
        val retiradasPreparadas = if (dto.faturasReserva != null && (dto.faturasReserva.isNotEmpty() || retiradasAntes.orEmpty().isNotEmpty()))
            carregamentoServico.prepararRetiradas(dto.ordemCarregamento.DocEntry ?: 0, dto.faturasReserva) else null

        verificar()
        val ordemCriada = if(isNewOrder){
            carregamentoServico.save(dto.ordemCarregamento).tryGetValue<Carregamento>()
        }else{
            val id = dto.ordemCarregamento.DocEntry.toString()

            dto.ordemCarregamento.docEntryQuantity = null
            dto.ordemCarregamento.Weight1 = null

            //O status so muda por gerar, cancelar ou /status: a edicao nunca o envia, e responde com o que esta no SAP.
            dto.ordemCarregamento.U_Status = null
            carregamentoServico.update(dto.ordemCarregamento, id)
            dto.ordemCarregamento.U_Status = atual?.U_Status
            dto.ordemCarregamento
            //TODO arrumar esse updatge provavelmente se fizer o bind no front vai funcionar
            //carregamentoServico.update(dto.ordemCarregamento,dto.ordemCarregamento.DocEntry.toString())!!.tryGetValue<Carregamento>()
        }

        //So desfaz as retiradas se esta chamada chegou a grava-las (a tentativa que falha pode ter mudado parte).
        var retiradasTentadas = false
        try {
            val itensAdicionar = pedidosAdicionar.mapNotNull { order ->
                val upd = CarregamentoService.vinculoDoPedido(order, ordemCriada.DocEntry?.toString(), comDestino)
                if (upd == null) logger.warn("Carregamento ${ordemCriada.DocEntry} - ${descricaoPedido(order)} cancelado/fechado no SAP, nao vinculado")
                upd?.let { BatchItem(BatchMethod.PATCH, it, pedidoVendaService, descricao = descricaoPedido(order)) }
            }

            val itensRemover = if (pedidosRemover.isEmpty()) emptyList()
                else CarregamentoService.itensDeLiberacao(pedidosRemover, ordemCriada.DocEntry!!, pedidoVendaService, comDestino)

            if (retiradasPreparadas != null) {
                verificar()
                retiradasTentadas = true
                carregamentoServico.gravarRetiradas(ordemCriada.DocEntry!!, retiradasPreparadas)
            }

            if (itensAdicionar.isNotEmpty() || itensRemover.isNotEmpty()) {
                verificar()
                batchService.run(BatchList().also { lista -> (itensAdicionar + itensRemover).forEach { lista.add(it) } })
            }
            registrarAcao(ordemCriada.DocEntry!!, usuario, if (isNewOrder) "Criada" else "Alterada")
        }catch (e : Exception){
            if(isNewOrder){
                //So status e historico: o objeto devolvido pelo SAP reenviaria os outros campos (ex.: U_custoFrete).
                carregamentoServico.update(mapOf("U_Status" to "Falhou", "U_usuario" to usuario, "U_acao" to acaoComErro("Falhou", e)),
                    ordemCriada.DocEntry.toString())
            }
            if (retiradasAntes != null && retiradasTentadas) runCatching { carregamentoServico.salvarRetiradas(ordemCriada.DocEntry!!, retiradasAntes) }
                .onFailure { logger.error("Carregamento ${ordemCriada.DocEntry} - retiradas nao voltaram ao estado anterior", it) }
            //Depois de devolver as retiradas: a versao "recusada" do historico ja mostra o estado final.
            if (!isNewOrder) registrarAcao(ordemCriada.DocEntry!!, usuario, acaoComErro("Alteração recusada", e))
            throw e
        }
        return ordemCriada
    }

    @PostMapping("/{id}/cancel")
    fun cancel(@PathVariable id : String, auth : Authentication): ResponseEntity<Any> {
        if(auth !is User)
            return ResponseEntity.noContent().build()

        val ordem = id.toIntOrNull() ?: return ResponseEntity.badRequest().body(mapOf("mensagem" to "Ordem invalida."))
        return try {
            travaCarregamento.executarCarregamento(ordem) { verificar ->
                ResponseEntity.ok(carregamentoServico.cancelar(id, nomeUsuario(auth), notasConferidas(ordem), verificar))
            }
        } catch (e: ConflitoDeVersaoException) {
            ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))
        } catch (e: CancelamentoRecusadoException) {
            ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))
        }
    }

    @PostMapping("/save-carregamento")
    fun saveCarregamento(@RequestBody ordem: Carregamento): ResponseEntity<Any> {
        return try {
            if(ordem.U_Status.isNullOrEmpty()) {
                ordem.U_Status = "Aberto"
            }

            ordem.ignorarCustoFrete()
            val ordemCriada = carregamentoServico.save(ordem).tryGetValue<Carregamento>()
            ResponseEntity.ok(ordemCriada)
        } catch (e: Exception) {
            logger.error("Erro ao salvar ordem de carregamento", e)
            ResponseEntity.badRequest().body(mapOf("error" to e.message))
        }
    }

    @GetMapping("estoque-em-carregamento-itens")
    fun getEstoqueEmCarregamentoItens(): Map<String, Double> = carregamentoServico.estoqueEmCarregamentoPorItem()

    @PostMapping("/generate-from-loading-order/{docEntry}")
    fun saveForAngular(@PathVariable docEntry: Int, @RequestBody lotesAgrupados: List<BatchesGroupByItemCode>,
                       auth: Authentication?): ResponseEntity<Any> {
        try {
            return travaCarregamento.executarCarregamento(docEntry) { verificar ->
                ResponseEntity.ok(gerarNotas(docEntry, lotesAgrupados, nomeUsuario(auth), verificar))
            }
        } catch (e: RecusaDeNegocio) {
            return ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))
        } catch (e: IcmsPendente) {
            return ResponseEntity.status(409).body(mapOf("mensagem" to e.message))
        }
    }

    /** O frete ja cobrado dos pedidos que tem frete. Sem saber o valor certo, nenhuma nota sai: cobrar de novo ou de menos nao tem conserto facil. */
    private fun fretesCobrados(docEntry: Int, pedidos: List<OrderSales>): Map<Int, FreteCobrado> {
        val comFrete = pedidos.filter { p -> p.documentAdditionalExpenses.any { it.LineTotal != 0.0 } }
        val fretes = try {
            carregamentoServico.fretesCobrados(comFrete.mapNotNull { it.DocEntry?.toIntOrNull() })
        } catch (e: Exception) {
            logger.error("Carregamento $docEntry - frete ja cobrado nao lido", e)
            throw RecusaDeNegocio(FRETE_NAO_CONFERIDO)
        }
        comFrete.forEach { pedido ->
            val frete = fretes[pedido.DocEntry?.toIntOrNull()] ?: throw RecusaDeNegocio(FRETE_NAO_CONFERIDO)
            if (frete.misturado) throw RecusaDeNegocio("O ${descricaoPedido(pedido)} já tem nota ou devolução com frete junto com outro pedido, e o " +
                "portal não consegue saber quanto do frete falta cobrar. Nenhuma nota foi gerada; fature este pedido no SAP.")
            if (frete.valor.signum() != 0)
                logger.info("Carregamento $docEntry - ${descricaoPedido(pedido)}: frete ${pedido.totalDespesaAdicional()}, ja cobrado ${frete.valor}")
        }
        return fretes
    }

    /** So para o PIX, e so quando o pedido tem frete sem valor negociado: e raro. */
    private fun fretesDesonerados(docEntry: Int, comPix: List<OrderSales>): Map<Int, Map<Int, BigDecimal>> = try {
        carregamentoServico.fretesDesonerados(comPix
            .filter { p -> p.documentAdditionalExpenses.any { it.LineTotal != 0.0 && !it.temFreteNegociado() } }.mapNotNull { it.DocEntry?.toIntOrNull() })
    } catch (e: Exception) {
        logger.error("Carregamento $docEntry - ICMS desonerado do frete nao lido", e)
        throw RecusaDeNegocio(FRETE_NAO_CONFERIDO)
    }

    private fun ordemAberta(docEntry: Int, dados: OData): Carregamento = dados.tryGetValue<Carregamento>().also { ordem ->
        if (ordem.U_Status != "Aberto")
            throw RecusaDeNegocio("A ordem $docEntry está ${ordem.U_Status ?: "sem status"}. Só uma ordem aberta pode gerar notas.")
    }

    private fun gerarNotas(docEntry: Int, lotesAgrupados: List<BatchesGroupByItemCode>, usuario: String,
                           verificar: () -> Unit): List<BatchResponse> {
        //Nunca gerar de novo: uma NF de venda futura com saldo aceitaria uma segunda entrega. Se ja
        //existe nota/entrega da ordem (ex.: tentativa anterior que gravou e nao fechou), so fecha a
        //ordem e os pedidos dela.
        val jaGeradas = notasConferidas(docEntry)
        //Depois de importar so parte das notas do SAP a ordem ainda tem pendencia: so fecha quando toda linha da ordem
        //esta coberta por NF/entrega ligada a ela (cobertura por linha, ver planoDeGeracao).
        val estado = if (jaGeradas.isEmpty()) null else carregamentoServico.getByIdComEtag(docEntry)
        val carregamentoAtual = ordemAberta(docEntry, estado?.first ?: carregamentoServico.getById(docEntry.toString()))
        //Recusa antes de gerar qualquer coisa: pedido ja faturado no SAP e ainda nao ligado manda importar; nota so parcial nao se gera.
        val plano = carregamentoServico.planoDeGeracao(docEntry)
        plano.recusa()?.let { throw RecusaDeNegocio(it) }
        val retiradasAtuais = carregamentoAtual.retiradasDeFatura()
        val faltantes = if (estado == null) retiradasAtuais else carregamentoServico.retiradasFaltantes(docEntry, retiradasAtuais)
        if (estado != null && plano.aGerar.isEmpty()) {
            if (faltantes.isNotEmpty()) return gerarEntregasFaltantes(docEntry, lotesAgrupados, usuario, carregamentoAtual, faltantes, estado.second, jaGeradas, verificar)
            //Nunca fecha pedido de venda neste caminho (retentativa depois de notas ja emitidas): so a ordem de carregamento.
            verificar()
            fecharOrdem(docEntry, usuario, "Fechada (as notas já existiam)")
            throw Exception("A ordem $docEntry ja tem notas geradas (${jaGeradas.mapNotNull { it.docNum }.distinct().joinToString()}). " +
                "Ela foi marcada como Fechada; confira na aba Notas Emitidas.")
        }
        //Daqui: ha linha a faturar (ordem nova, ou ordem com notas importadas e linhas ainda sem nota).
        if (estado != null) CarregamentoService.validarLotesDasEntregas(faltantes, lotesAgrupados)?.let { throw RecusaDeNegocio(it) }

        val docEntrys = plano.aGerar.map { it.first }.distinct()
        return travaCarregamento.executarFaturamentoPedidos(docEntrys) { verificarPedidos ->
            faturarPedidos(docEntry, docEntrys, lotesAgrupados, usuario, carregamentoAtual, plano, faltantes, jaGeradas) { verificar(); verificarPedidos() }
        }
    }

    /** Dentro da trava dos pedidos: o frete ja cobrado e lido e a nota enviada sem outra ordem faturar o mesmo pedido no meio. */
    private fun faturarPedidos(docEntry: Int, docEntrys: List<Int>, lotesAgrupados: List<BatchesGroupByItemCode>, usuario: String,
                               carregamentoAtual: Carregamento, plano: PlanoDeGeracao, faltantes: List<CarregamentoLinha>,
                               jaGeradas: List<Document>, verificar: () -> Unit): List<BatchResponse> {
        fun lerPedidos() = if (docEntrys.isEmpty()) emptyList()
            else pedidoVendaService.getAll(OrderSales::class.java, Filter("DocEntry", docEntrys, Condicao.IN))
        val lidos = lerPedidos()
        val pendentes = lidos.filter { desonerado?.pendente(it) == true }
        pendentes.forEach { pedido ->
            verificar()
            try {
                desonerado!!.garantir(pedido.DocEntry!!.toInt())
            } catch (e: DescontoNoCabecalhoException) {
                logger.warn("Carregamento $docEntry - ${e.paraLog}")
                throw RecusaDeNegocio("${e.message} Nenhuma nota foi gerada.")
            } catch (e: CalculoRecusadoException) {
                logger.warn("Carregamento $docEntry - ${e.message}")
                throw RecusaDeNegocio("${desonerado!!.explicar(e)} Nenhuma nota foi gerada.")
            } catch (e: Exception) {
                logger.error("Carregamento $docEntry - ICMS desonerado do ${descricaoPedido(pedido)} nao calculado", e)
                throw IcmsPendente("O ${descricaoPedido(pedido)} ainda está calculando o ICMS desonerado. Nenhuma nota foi gerada; aguarde alguns segundos e tente novamente. Se continuar, procure a Tecnologia.")
            }
        }
        //o calculo muda o preco: a nota sai com o pedido lido de novo
        val pedidos = if (pendentes.isEmpty()) lidos else lerPedidos()
        val carregamento = if (pendentes.isEmpty()) carregamentoAtual
            else ordemAberta(docEntry, carregamentoServico.getById(docEntry.toString()))
        val planejados = CarregamentoService.pedidosParaFaturar(pedidos, docEntry, plano.aGerar)
        //Plano e leitura dos pedidos sao duas consultas: se a ordem mudou entre elas, nada e gerado.
        if (CarregamentoService.linhasForaDoLote(plano.aGerar, planejados).isNotEmpty()) throw RecusaDeNegocio(CarregamentoService.ORDEM_MUDOU)

        val fretes = fretesCobrados(docEntry, planejados.map { it.first })
        //Fica de fora so o pedido que o SAP recusaria: no mesmo changeset, a recusa dele desfaria as notas dos outros.
        val (divididos, aFaturar) = planejados.partition { (p, linhas) ->
            CarregamentoService.freteDeVendaFuturaDividido(p, linhas, fretes[p.DocEntry?.toIntOrNull()]) }

        val porPedido = lotesAgrupados.any { it.DocEntry != null }
        //Mesmo DocEntry pode existir na ORDR e na OINV: o lote do pedido nunca casa com o da fatura.
        val lotesDePedido = lotesAgrupados.filter { it.BaseType != DocumentTypes.oInvoices.value }

        aFaturar.forEach { (order, linhas) ->
            linhas.forEach { currentItem ->
                    val lotesDoItem = if (porPedido)
                        CarregamentoService.loteDaLinha(lotesDePedido, order.DocEntry?.toIntOrNull(), currentItem)
                    else
                        lotesAgrupados.find { it.ItemCode == currentItem.ItemCode }

                    if (lotesDoItem != null) {
                        currentItem.BatchNumbers = if (porPedido)
                            lotesDoItem.Batches ?: emptyList()
                        else
                            lotesDoItem.getBachesBy(currentItem)
                        logSelecaoIncompletaDeLote(docEntry, order, currentItem)
                    } else {
                        logger.warn("Carregamento $docEntry - Pedido ${order.docNum ?: order.docEntry} sem lote: ${detalharLinhaLote(currentItem)}")
                    }
                }
        }

        val lotesParaFaturamento = mutableListOf<Pair<OrderSales, Document>>()
        val invoiceBatchList = BatchList()
        val pedidosParaFechar = mutableListOf<String>()
        val semBaixa = pixAntesDeFaturar?.conferir(aFaturar.mapNotNull { it.first.DocEntry?.toIntOrNull() }.distinct()).orEmpty()
        if (semBaixa.isNotEmpty()) throw RecusaDeNegocio(
            aFaturar.filter { it.first.DocEntry?.toIntOrNull() in semBaixa }.joinToString(", ") { descricaoPedido(it.first) } +
                ": o PIX foi pago no banco e a baixa no SAP ainda não foi confirmada. Nenhuma nota foi gerada; tente novamente em instantes. " +
                "Se continuar, procure o financeiro e informe o adiantamento Nº ${semBaixa.values.flatten().distinct().joinToString()}.")
        //Uma consulta para todos os pedidos da ordem; so quem tem PIX pago ganha abatimento na nota.
        val pixPagos = carregamentoServico.pixPagosPorPedido(pedidos.mapNotNull { it.DocEntry?.toIntOrNull() })

        val totaisEsperados = mutableMapOf<Int, BigDecimal>()
        val fretesDesonerados = fretesDesonerados(docEntry, aFaturar.map { it.first }.filter { it.DocEntry?.toIntOrNull() in pixPagos })

        aFaturar.forEach { (pedido, linhasDoCarregamento) ->
            val bplId = pedido.getBPL_IDAssignedToInvoice()
            val sequenceCodes = carregamentoServico.procuraSequenceCode(bplId)
            val seqCodeValue = sequenceCodes.firstOrNull()?.SeqCode
                ?: throw Exception("SeqCode não encontrado para a filial $bplId")

            logger.info("Carregamento $docEntry - Pedido ${pedido.docNum ?: pedido.docEntry}: ${linhasDoCarregamento.size} linhas -> " +
                linhasDoCarregamento.joinToString(" | ") { detalharLinhaLote(it) })
            val pedidoParaFaturar = OrderSales(pedido.CardCode, pedido.DocDueDate, linhasDoCarregamento, bplId).also { p ->
                p.docObjectCode = pedido.docObjectCode
                p.salesPersonCode = pedido.salesPersonCode
                p.paymentGroupCode = pedido.paymentGroupCode
                p.model = pedido.model
                p.journalMemo = pedido.journalMemo
                p.docDate = pedido.docDate
                p.controlAccount = pedido.controlAccount
                p.documentAdditionalExpenses = fretes[pedido.DocEntry?.toIntOrNull()]?.let { CarregamentoService.despesasDaNota(pedido, it) } ?: mutableListOf()
            }

            val documento = pedidoParaFaturar.toDocument(DocumentTypes.oInvoices, seqCodeValue)

            documento.AttachmentEntry = if (copiarAnexo) pedido.AttachmentEntry else SEM_ANEXO
            documento.getOrCreateTaxExtension().Vehicle = carregamento.U_placa
            documento.getOrCreateTaxExtension().Carrier = carregamento.U_transportadora
            documento.ClosingRemarks = "Motorista: ${carregamento.U_motorista}. Ordem: ${carregamento.DocEntry}"
            documento.U_faturadoOrdemCarregamento = docEntry
            CarregamentoService.copiarVendaFutura(pedido, documento)
            documento.discountPercent = CarregamentoService.descontoDaNota(pedido, documento, desonerado?.calculaNaFilial(pedido) == true)?.toDouble()
                ?: throw RecusaDeNegocio("O ${descricaoPedido(pedido)} já tem linha faturada e o SAP mudou o desconto dele. Nenhuma nota foi gerada; " +
                    "fature este pedido no SAP conferindo o desconto.")
            pixPagos[pedido.DocEntry?.toIntOrNull()]?.let { pix ->
                val totalNota = CarregamentoService.totalNotaParaPix(pedido, documento, fretesDesonerados[pedido.DocEntry?.toIntOrNull()].orEmpty())
                    ?: throw RecusaDeNegocio("O ${descricaoPedido(pedido)} está sem o total do SAP para calcular o abatimento do PIX.")
                documento.downPaymentsToDraw = CarregamentoService.abatimentosDoPix(pix, totalNota)
                pedido.DocEntry?.toIntOrNull()?.let { totaisEsperados[it] = totalNota }
            }
            //Com Comments preenchido o SAP nao acrescenta o "Based On ..." que poria sozinho.
            documento.comments = CarregamentoService.observacaoComOrdem(docEntry, pedido.comments,
                pedido.docNum?.let { "Based On Sales Orders $it." })

            documento.docDate = null
            documento.DocDueDate = null

            lotesParaFaturamento.add(pedido to documento)
            invoiceBatchList.add(BatchItem(BatchMethod.POST, documento, invoiceService, descricao = descricaoPedido(pedido)))
            val orderId = pedido.DocEntry ?: pedido.docEntry?.toString()
                ?: throw IllegalStateException("DocEntry do pedido nao encontrado para fechamento")
            //Linha aberta fora desta ordem (ex.: com documento de destino, nao vinculada): fechar o pedido a perderia.
            if (pedido.DocumentLines.none { it.LineStatus != DocumentStatus.bost_Close.typeName && it.U_ORD_CARREGAMENTO != docEntry })
                pedidosParaFechar.add(orderId)
        }

        //Entregas de fatura de reserva vao no mesmo changeset das notas: falhou uma, nada fica.
        val entregas = entregasEmLote(docEntry, carregamento, lotesAgrupados, faltantes)
        if (CarregamentoService.nadaParaGerar(aFaturar.size, entregas.size) && divididos.isNotEmpty())
            throw RecusaDeNegocio(CarregamentoService.avisoFreteDividido(divididos.map { it.first }, comNotas = jaGeradas.isNotEmpty(), geradas = false,
                soNoSap = if (jaGeradas.isEmpty()) soNoSap(docEntry, divididos) else emptyList()))
        if (CarregamentoService.nadaParaGerar(aFaturar.size, entregas.size))
            throw RecusaDeNegocio(CarregamentoService.NADA_PARA_FATURAR)
        entregas.forEach { invoiceBatchList.add(it) }

        val resposta = try {
            verificar()
            confirmandoEnvio(docEntry, jaGeradas) { enviarNotas(docEntry, invoiceBatchList, lotesParaFaturamento, pixPagos, totaisEsperados, verificar) }
        } catch (original: Exception) {
            val descricaoDosPedidos = pedidos.mapNotNull { p -> p.DocEntry?.toIntOrNull()?.let { it to descricaoPedido(p) } }.toMap()
            val mensagem = original.message.orEmpty()
            val e = if (original is BatchRecusadoException) {
                val doPix = CarregamentoService.comPedidoDoPix(mensagem, pixPagos, descricaoDosPedidos)
                val corrigida = if (original.recusaAtomica == null) doPix else CarregamentoService.comNadaGerado(doPix, invoiceBatchList.count())
                if (corrigida == mensagem) original
                else BatchRecusadoException(corrigida, original.recusaAtomica).apply { initCause(original) }
            } else original
            logger.error("Erro ao finalizar notas do carregamento $docEntry: ${e.message}", e)
            registrarAcao(docEntry, usuario, acaoDoEnvio("Geração de notas", e))
            lotesParaFaturamento.forEach { (pedido, documento) ->
                val linhasDoCarregamento = aFaturar.firstOrNull { it.first === pedido }?.second.orEmpty()
                val payload = objectMapper.writeValueAsString(documento)
                logger.error(
                    "Carregamento $docEntry - Pedido ${pedido.docNum ?: pedido.docEntry} payload enviado ao SAP: $payload"
                )
                logger.error("Carregamento $docEntry - Pedido ${pedido.docNum ?: pedido.docEntry} linhas para faturamento: " +
                    linhasDoCarregamento.joinToString(" | ") { detalharLinhaLote(it) })
            }
            if (br.andrew.sap.services.documents.CalculoDesoneradoPedido.recusouPendente(e.message)) throw IcmsPendente(e.message!!)
            throw e
        }

        historico?.registrarNotasEmitidas(resposta, "Ordem de carregamento $docEntry")

        //Notas e entregas gravadas: a ordem fecha aqui, sem depender da tela nem do fechamento dos
        //pedidos. Fechar pedido e arrumacao: um por vez, porque o SAP as vezes ja fechou o pedido todo
        //faturado e recusa fechar de novo - num changeset unico essa recusa desfazia o fechamento dos
        //outros. Falha so registra: devolver erro faria a tela tentar faturar outra vez.
        //Antes de fechar, le a cobertura gravada de novo: o plano de antes nao basta. Se sobrou algo a ordem fica Aberta e so
        //fecham os pedidos sem linha pendente; se nao deu para conferir, nada fecha.
        val resumo = "Notas geradas: ${aFaturar.size} nota(s) e ${entregas.size} entrega(s)"
        val conferencia = runCatching { carregamentoServico.planoDeGeracao(docEntry) to
            carregamentoServico.retiradasPendentes(docEntry, carregamento.retiradasDeFatura()) }
        val planoFinal = conferencia.getOrNull()
        val sobra = planoFinal?.let { CarregamentoService.pendenciaAposGerar(it.first, it.second) }
        when {
            planoFinal == null -> {
                logger.warn("Carregamento $docEntry - notas geradas, mas a cobertura nao foi conferida; ordem e pedidos nao fecham: ${conferencia.exceptionOrNull()?.message}")
                registrarAcao(docEntry, usuario, "$resumo; fechamento pendente: não foi possível conferir a cobertura")
            }
            sobra != null -> {
                logger.warn("Carregamento $docEntry - notas geradas, mas a ordem continua Aberta: $sobra")
                registrarAcao(docEntry, usuario, "$resumo; a ordem continua Aberta: $sobra".take(254))
            }
            else -> fecharOrdem(docEntry, usuario, resumo)
        }
        fecharPedidos(docEntry, planoFinal?.let { CarregamentoService.pedidosFechaveis(pedidosParaFechar, it.first) }.orEmpty())
        //Tudo que podia ser gerado ja esta gravado. Volta como recusa porque, com 200, a tela so diria que deu certo.
        if (divididos.isNotEmpty())
            throw RecusaDeNegocio(CarregamentoService.avisoFreteDividido(divididos.map { it.first }, comNotas = true, geradas = true))
        return resposta
    }

    /** Sem conseguir conferir, manda faturar no SAP: isso sempre da para fazer. */
    private fun soNoSap(docEntry: Int, divididos: List<Pair<OrderSales, List<br.andrew.sap.model.sap.documents.base.DocumentLines>>>): List<OrderSales> = try {
        val comDestino = carregamentoServico.linhasComDestino(divididos.mapNotNull { it.first.DocEntry?.toIntOrNull() })
        divididos.filter { (p, linhas) -> CarregamentoService.temProdutoSoNoSap(p, linhas, comDestino) }.map { it.first }
    } catch (e: Exception) {
        logger.warn("Carregamento $docEntry - linhas com documento de destino nao conferidas", e)
        divididos.map { it.first }
    }

    private fun entregasEmLote(docEntry: Int, carregamento: Carregamento, lotesAgrupados: List<BatchesGroupByItemCode>,
                               retiradas: List<CarregamentoLinha>): List<BatchItem> {
        val porPedido = lotesAgrupados.any { it.DocEntry != null }
        return carregamentoServico.entregasDaOrdem(carregamento, retiradas) { fatura, linha ->
            val lotesDaLinha = if (porPedido)
                lotesAgrupados.find { it.BaseType == DocumentTypes.oInvoices.value && it.DocEntry == fatura &&
                    it.ItemCode == linha.ItemCode && it.BaseLine == linha.BaseLine }
            else
                lotesAgrupados.find { it.ItemCode == linha.ItemCode }
            when {
                lotesDaLinha == null -> listOf<br.andrew.sap.model.producao.BatchStock>().also {
                    logger.warn("Carregamento $docEntry - Fatura $fatura sem lote: ${detalharLinhaLote(linha)}")
                }
                porPedido -> lotesDaLinha.Batches ?: emptyList()
                else -> lotesDaLinha.getBachesBy(linha)
            }
        }.map { (entrega, numeroNF) ->
            entrega.U_faturadoOrdemCarregamento = docEntry
            if (!copiarAnexo) entrega.AttachmentEntry = SEM_ANEXO
            entrega.getOrCreateTaxExtension().Vehicle = carregamento.U_placa
            entrega.getOrCreateTaxExtension().Carrier = carregamento.U_transportadora
            entrega.ClosingRemarks = "Motorista: ${carregamento.U_motorista}. Ordem: ${carregamento.DocEntry}"
            BatchItem(BatchMethod.POST, entrega, deliveryService, descricao = "NF de venda futura ${numeroNF ?: "?"}")
        }
    }

    //Ordem com notas ja emitidas e pedidos completos, mas com retirada de NF de venda futura sem entrega (ou com
    //entrega parcial): gera so a entrega do que falta, no mesmo fluxo, e fecha so a ordem (nao os pedidos).
    private fun gerarEntregasFaltantes(docEntry: Int, lotesAgrupados: List<BatchesGroupByItemCode>, usuario: String,
                                       carregamento: Carregamento, faltantes: List<CarregamentoLinha>, etagLeitura: String?,
                                       jaGeradas: List<Document>, verificar: () -> Unit): List<BatchResponse> {
        CarregamentoService.validarLotesDasEntregas(faltantes, lotesAgrupados)?.let { throw RecusaDeNegocio(it) }
        val entregas = entregasEmLote(docEntry, carregamento, lotesAgrupados, faltantes)
        verificar()
        val resposta = try {
            confirmandoEnvio(docEntry, jaGeradas) { batchService.run(BatchList().also { lista -> entregas.forEach { lista.add(it) } }) }
        } catch (e: Exception) {
            logger.error("Erro ao gerar entregas faltantes do carregamento $docEntry: ${e.message}", e)
            registrarAcao(docEntry, usuario, acaoDoEnvio("Geração de entregas", e))
            throw e
        }
        //Pedidos de venda ja foram faturados/fechados pelo fluxo que gerou as notas: aqui so fecha a ordem, condicional ao
        //ETag da leitura. Se a ordem mudou no meio (412), ela continua Aberta com as entregas ja geradas: a nova chamada
        //cai no ramo "sem pendencia" e so fecha a ordem; nada fica preso.
        val fechou = carregamentoServico.updateIfMatch(mapOf("U_Status" to "Fechado", "U_usuario" to usuario,
            "U_acao" to "Entregas geradas: ${entregas.size} entrega(s) (as notas já existiam)"), docEntry.toString(), etagLeitura)
        if (!fechou)
            throw RecusaDeNegocio("As entregas foram geradas, mas a ordem foi alterada por outro usuário antes de fechar; recarregue e feche a ordem.")
        return resposta
    }

    private fun fecharPedidos(docEntry: Int, ids: List<String>) {
        ids.forEach { id ->
            try {
                pedidoVendaService.close(id)
            } catch (e: Exception) {
                logger.warn("Carregamento $docEntry - nota gerada, mas o pedido DocEntry $id nao fechou: ${e.message}")
            }
        }
    }

    private val sincronizandoNotas = java.util.concurrent.locks.ReentrantLock()

    //Chamado com as notas ja gravadas: fechar nunca pode falhar por causa do historico. Se a gravacao com
    //usuario/acao for recusada (ex.: Service Layer com metadado velho depois de criar os campos, "Property
    //'U_acao' is invalid"), fecha so o status - a tela daria erro mesmo com as notas criadas.
    private fun fecharOrdem(docEntry: Int, usuario: String, acao: String) {
        try {
            carregamentoServico.update(mapOf("U_Status" to "Fechado", "U_usuario" to usuario, "U_acao" to acao), docEntry.toString())
        } catch (e: Exception) {
            logger.warn("Carregamento $docEntry - fechamento sem historico (usuario/acao): ${e.message}")
            carregamentoServico.update(mapOf("U_Status" to "Fechado"), docEntry.toString())
        }
    }

    //Tentativa que nao gravou nada tambem vai para o historico; falhar aqui nao esconde o erro original.
    private fun registrarAcao(docEntry: Int, usuario: String, acao: String) {
        runCatching { carregamentoServico.update(mapOf("U_usuario" to usuario, "U_acao" to acao), docEntry.toString()) }
            .onFailure { logger.warn("Carregamento $docEntry - historico nao gravado: ${it.message}") }
    }

    private fun acaoComErro(acao: String, e: Exception) = "$acao: ${e.message}".take(254)

    private fun acaoDoEnvio(acao: String, e: Exception) =
        when (e) {
            is OperacaoIncertaException -> "$acao com resultado não confirmado: ${e.cause?.message}".take(254)
            is SapIndisponivelException -> acaoComErro("$acao não enviada", e)
            else -> acaoComErro("$acao recusada", e)
        }

    /**
     * Notas e entregas da ordem, depois de resolver um envio anterior sem resposta: se apareceu documento que nao havia antes dele, o SAP
     * gravou (o changeset e um so) e a ordem segue a partir do que existe; se nao apareceu, recusa ate a anotacao vencer.
     */
    private fun notasConferidas(ordem: Int): List<Document> {
        //Antes de ler as notas: se vencer no meio, as notas lidas ja sao posteriores a espera.
        val envio = travaCarregamento.envioPendente(ordem)
        val notas = getNotasByCarregamentos(ordem)
        if (envio != null) {
            val antes = envio.split('|').drop(1).toSet()
            if (notas.all { marca(it) in antes }) throw envioIncerto(ordem)
            travaCarregamento.esquecerEnvio(ordem, envio)
        }
        return notas
    }

    /**
     * Um envio ao SAP que cria notas ou entregas da ordem. Fica anotado antes de sair, com as notas que ja havia: so a resposta do SAP
     * (ou a certeza de que nada saiu daqui, [nadaEnviado]) apaga a anotacao. Sem resposta, vira [OperacaoIncertaException] e a ordem
     * espera [carenciaEnvio] ([notasConferidas]).
     */
    private fun <T> confirmandoEnvio(ordem: Int, jaGeradas: List<Document>, enviar: () -> T): T {
        val envio = (listOf(UUID.randomUUID().toString()) + jaGeradas.map(::marca)).joinToString("|")
        travaCarregamento.anotarEnvio(ordem, envio, PRAZO_ENVIO)
        val resposta = try { enviar() } catch (e: Exception) {
            //Recusa do SAP, ou trava perdida entre duas tentativas recusadas: nada foi gravado.
            if (e is BatchRecusadoException || e is SapGenericException || e is HttpClientErrorException || e is ContratoOcupadoException) {
                travaCarregamento.esquecerEnvio(ordem, envio)
                throw e
            }
            if (nadaEnviado(e)) {
                travaCarregamento.esquecerEnvio(ordem, envio)
                throw SapIndisponivelException(e)
            }
            runCatching { travaCarregamento.anotarEnvio(ordem, envio, carenciaEnvio) }
                .onFailure { logger.error("Carregamento $ordem - envio sem resposta nao anotado de novo; vale a anotacao de antes do envio", it) }
            throw envioIncerto(ordem, e)
        }
        travaCarregamento.esquecerEnvio(ordem, envio)
        return resposta
    }

    private fun marca(nota: Document) = "${nota.docObjectCode}:${nota.docEntry}"

    private fun envioIncerto(ordem: Int, causa: Exception? = null) = OperacaoIncertaException("Resultado não confirmado: não se sabe se o SAP " +
        "gravou as notas da ordem $ordem. Aguarde alguns minutos e tente de novo: se elas já existirem, serão aproveitadas.", causa)

    //Nome de quem usa a tela; o UserSign do SAP e sempre o usuario do Service Layer. No Keycloak o
    //userName e o preferred_username (CPF): o nome vem em _name (claim "name").
    private fun nomeUsuario(auth: Authentication?): String =
        (auth as? User)?._name?.takeIf { it.isNotBlank() } ?: (auth as? User)?.userName?.takeIf { it.isNotBlank() }
            ?: auth?.name?.takeIf { it.isNotBlank() } ?: "desconhecido"


    private fun logSelecaoIncompletaDeLote(docEntry: Int, pedido: OrderSales, line: br.andrew.sap.model.sap.documents.base.DocumentLines) {
        val quantidadeLinha = BigDecimal(line.Quantity)
        val quantidadeLotes = line.BatchNumbers.fold(BigDecimal.ZERO) { acc, batch -> acc + BigDecimal(batch.Quantity) }
        if (quantidadeLinha.compareTo(quantidadeLotes) != 0) {
            logger.warn("Carregamento $docEntry - Pedido ${pedido.docNum ?: pedido.docEntry} com seleção incompleta de lote: ${detalharLinhaLote(line)}")
        }
    }

    private fun detalharLinhaLote(line: br.andrew.sap.model.sap.documents.base.DocumentLines): String {
        val quantidadeLotes = line.BatchNumbers.fold(BigDecimal.ZERO) { acc, batch -> acc + BigDecimal(batch.Quantity) }
        val lotes = if (line.BatchNumbers.isEmpty()) {
            "sem lotes"
        } else {
            line.BatchNumbers.joinToString(",") { "${it.BatchNumber}:${it.Quantity}" }
        }
        return "Item=${line.ItemCode} Qty=${line.Quantity} QtyLotes=$quantidadeLotes Whs=${line.WarehouseCode} LineDocEntry=${line.DocEntry} LineNum=${line.LineNum} Lotes=[$lotes]"
    }

    @PostMapping("/{id}/status")
    fun atualizarStatus(@PathVariable id: String, @RequestBody payload: Map<String, String>, auth: Authentication): ResponseEntity<Any> {
        if (auth !is User) {
            return ResponseEntity.noContent().build()
        }

        val ordem = id.toIntOrNull() ?: return ResponseEntity.badRequest().body(mapOf("mensagem" to "Ordem invalida."))
        return travaCarregamento.executarCarregamento(ordem) { verificar -> gravarStatus(ordem, payload, auth, verificar) }
    }

    private fun gravarStatus(ordem: Int, payload: Map<String, String>, auth: User, verificar: () -> Unit): ResponseEntity<Any> {
        val id = ordem.toString()
        //So o /cancel solta os pedidos e confere as notas: mudar o status aqui deixaria os pedidos presos a uma ordem cancelada.
        if (payload["U_Status"].equals("Cancelado", ignoreCase = true))
            return ResponseEntity.badRequest().body(mapOf("mensagem" to
                "O status não cancela a ordem: use a ação Cancelar (POST /carregamento/$id/cancel), que também solta os pedidos."))
        //Fechar so com a ordem Aberta e a cobertura completa (so NF ja ligada a esta ordem conta): a tela pode estar velha.
        //A gravacao e condicional ao ETag da releitura: se a ordem mudar no meio, 400 pedindo para recarregar.
        if (payload["U_Status"] == "Fechado") {
            val validacao = try { carregamentoServico.validarFechamento(ordem) } catch (e: Exception) {
                logger.error("Erro ao validar o fechamento do carregamento $id", e)
                return ResponseEntity.badRequest().body(mapOf("error" to e.message))
            }
            if (validacao.motivo != null) return ResponseEntity.badRequest().body(mapOf("mensagem" to validacao.motivo))
            verificar()
            return try {
                val gravou = carregamentoServico.updateIfMatch(payload + mapOf("U_usuario" to nomeUsuario(auth),
                    "U_acao" to "Status alterado para Fechado"), id, validacao.etag)
                if (gravou) ResponseEntity.ok(mapOf("message" to "Status atualizado com sucesso."))
                else ResponseEntity.badRequest().body(mapOf("mensagem" to ConflitoDeVersaoException().message))
            } catch (e: Exception) {
                logger.error("Erro ao atualizar status para o carregamento $id", e)
                ResponseEntity.badRequest().body(mapOf("error" to e.message))
            }
        }

        try {
            val (dados, etag) = carregamentoServico.getByIdComEtag(ordem)
            val atual = dados.tryGetValue<Carregamento>().U_Status
            //Cancelada ja soltou os pedidos e Fechada ja faturou: nenhuma das duas volta por aqui.
            if (atual in STATUS_FINAIS)
                return ResponseEntity.badRequest().body(mapOf("mensagem" to "A ordem $id está com o status $atual e não pode mais mudar de status."))
            verificar()
            val gravou = carregamentoServico.updateIfMatch(payload + mapOf("U_usuario" to nomeUsuario(auth),
                "U_acao" to "Status alterado para ${payload["U_Status"] ?: "?"}"), id, etag)
            return if (gravou) ResponseEntity.ok(mapOf("message" to "Status atualizado com sucesso."))
                else ResponseEntity.badRequest().body(mapOf("mensagem" to ConflitoDeVersaoException().message))
        } catch (e: ContratoOcupadoException) {
            throw e
        } catch (e: Exception) {
            logger.error("Erro ao atualizar status para o carregamento $id", e)
            return ResponseEntity.badRequest().body(mapOf("error" to e.message))
        }
    }

    @GetMapping("/{id}/detalhes")
    fun getDetalhes(@PathVariable id: Int): List<Carregamento> {
        return carregamentoServico.getTotaisPedidoseQuantidade(id)
    }

    @PostMapping("/{id}/logistica")
    fun updateLogistica(@PathVariable id: String, @RequestBody payload: LogisticaPayload, auth: Authentication): ResponseEntity<Any> {
        if (auth !is User) {
            return ResponseEntity.noContent().build()
        }

        if ((payload.U_custoFrete ?: 0.0) < 0)
            return ResponseEntity.badRequest().body(mapOf("mensagem" to "Custo do frete não pode ser negativo."))

        try {
            //Mesma regra da tela: so ordem Aberta e sem notas muda logistica.
            val ordem = carregamentoServico.getById(id).tryGetValue<Carregamento>()
            if (ordem.U_Status != "Aberto" || (id.toIntOrNull()?.let { getNotasByCarregamentos(it).isNotEmpty() } ?: false))
                return ResponseEntity.badRequest().body(mapOf("mensagem" to "Só é possível alterar a logística de uma ordem aberta e sem notas geradas."))
            val dadosParaAtualizar = mutableMapOf(
                "U_placa" to payload.U_placa,
                "U_motorista" to payload.U_motorista,
                "U_capacidadeCaminhao" to payload.U_capacidadeCaminhao,
                "U_transportadora" to payload.U_transportadora,
                "U_usuario" to nomeUsuario(auth),
                "U_acao" to "Logística alterada"
            )
            if (payload.custoFreteEnviado) dadosParaAtualizar["U_custoFrete"] = payload.U_custoFrete

            carregamentoServico.update(dadosParaAtualizar, id)
            return ResponseEntity.ok(mapOf("message" to "Dados de logística atualizados com sucesso."))
        } catch (e: Exception) {
            logger.error("Erro ao atualizar dados de logística para o carregamento $id", e)
            return ResponseEntity.badRequest().body(mapOf("error" to e.message))
        }
    }

    /**
     * Ordem cujas NFs foram emitidas direto no SAP: grava U_faturadoOrdemCarregamento nelas, o mesmo vinculo
     * de gerarNotas, e a ordem passa a mostra-las em /notas. Idempotente. Nao fecha a ordem: o operador
     * fecha quando todosFaturados = true (todas as linhas dos pedidos faturadas e sem retirada de NF de
     * venda futura pendente). Trava global: uma NF consolidada pode servir a duas ordens.
     * shortcut: trava so nesta instancia, como a de gerarNotas.
     */
    /** Linhas que a geracao de NF de saida faria agora (Quantity = linha inteira); 400 com o motivo se ha recusa. */
    @GetMapping("/{id}/linhas-a-gerar")
    fun linhasAGerar(@PathVariable id: Int): ResponseEntity<Any> {
        val plano = carregamentoServico.planoDeGeracao(id)
        plano.recusa()?.let { return ResponseEntity.badRequest().body(mapOf("mensagem" to it)) }
        return ResponseEntity.ok(plano.linhasAGerar.map {
            mapOf("DocEntry" to it.DocEntry, "LineNum" to it.LineNum, "DocNum" to it.DocNum, "ItemCode" to it.ItemCode, "Quantity" to it.Quantity,
                "WarehouseCode" to it.WhsCode, "CardCode" to it.CardCode, "CardName" to it.CardName)
        })
    }

    //So o necessario para decidir o vinculo; o ETag vem no header do GET.
    private val SELECT_VINCULO = "DocEntry,U_faturadoOrdemCarregamento"

    //GET enxuto; sem ETag no select tenta o GET completo, e sem ETag de jeito nenhum recusa: nunca grava sem If-Match.
    //tempos (opcional) recebe o tempo do GET do documento para a linha por NF logada no gravar.
    private fun lerVinculo(servico: br.andrew.sap.services.abstracts.EntitiesService<*>, id: Int, tempos: MutableMap<Int, String>? = null): LeituraNota {
        val t0 = System.nanoTime()
        var lida = servico.getByIdComEtag(id, SELECT_VINCULO)
        var medida = "get=${(System.nanoTime() - t0) / 1_000_000}ms"
        if (lida.second == null) {
            val t1 = System.nanoTime()
            lida = servico.getByIdComEtag(id)
            medida += " getFull=${(System.nanoTime() - t1) / 1_000_000}ms"
        }
        tempos?.put(id, medida)
        val etag = lida.second ?: throw Exception("O SAP nao devolveu o ETag do documento $id; nao e seguro vincular sem controle de versao.")
        return LeituraNota(lida.first["U_faturadoOrdemCarregamento"]?.toString()?.toDoubleOrNull()?.toInt() ?: 0, etag)
    }

    @PostMapping("/{id}/sincronizar-notas")
    fun sincronizarNotas(@PathVariable id: Int, auth: Authentication?): ResponseEntity<Any> {
        if (!sincronizandoNotas.tryLock())
            return ResponseEntity.badRequest().body(mapOf("mensagem" to "Ja ha uma sincronizacao de notas em andamento; aguarde terminar."))
        try {
            return travaCarregamento.executarCarregamento(id) { verificar ->
                //Tempo por passo (INFO, uma linha por chamada) para medir onde a sincronizacao gasta tempo.
                val inicio = System.nanoTime()
                var marca = inicio
                val passos = mutableListOf<String>()
                fun passo(nome: String) { val agora = System.nanoTime(); passos += "$nome=${(agora - marca) / 1_000_000}ms"; marca = agora }
                try {
                val ordem = carregamentoServico.getById(id.toString()).tryGetValue<Carregamento>()
                val retiradas = ordem.retiradasDeFatura()
                passo("ordem")
                //Todas as leituras antes de qualquer gravacao: se uma falhar, nada foi vinculado.
                //Linhas, NFs e entregas lidas ao mesmo tempo pelo sap-odbc.
                val (linhasDaOrdem, todasAsNotas) = carregamentoServico.linhasENotas(id)
                passo("leituras(${linhasDaOrdem.size} linhas, ${todasAsNotas.size} notas)")
                val candidatas = carregamentoServico.entregasCandidatas(id, retiradas)
                passo("entregasCandidatas")
                verificar()
                //Data da ordem = CreateDate do UDO (nao ha campo de data de saida em ORD_CARREGAMENTO).
                val (entregasVinculadas, entregasConflito) = CarregamentoService.vincularEntregas(id, retiradas,
                    candidatas, java.time.LocalDate.parse(ordem.CreateDate.take(10)),
                    lerAtual = { entrega -> lerVinculo(deliveryService, entrega) },
                    gravar = { entrega, etag -> deliveryService.updateIfMatch(mapOf("U_faturadoOrdemCarregamento" to id), entrega.toString(), etag) })
                passo("entregasRetirada")
                val retiradasPendentes = carregamentoServico.retiradasPendentes(id, retiradas)
                passo("retiradasPendentes")
                //NF (tipo 13) e entrega feita direto do pedido (tipo 15) sao ligadas do mesmo jeito, cada uma pelo seu servico.
                fun vincularDoTipo(tipo: Int, servico: br.andrew.sap.services.abstracts.EntitiesService<*>): SincronizacaoNotas {
                    val tempos = mutableMapOf<Int, String>()
                    return CarregamentoService.vincularNotas(id, linhasDaOrdem, todasAsNotas.filter { it.Tipo == tipo }, retiradasPendentes,
                        lerAtual = { nota -> lerVinculo(servico, nota, tempos) },
                        gravar = { nota, etag ->
                            val t = System.nanoTime()
                            try { servico.updateIfMatch(mapOf("U_faturadoOrdemCarregamento" to id), nota.toString(), etag) }
                            finally { logger.info("Carregamento $id - nf $nota: ${tempos.remove(nota)} patch=${(System.nanoTime() - t) / 1_000_000}ms") }
                        })
                }
                val nfs = vincularDoTipo(13, invoiceService)
                passo("nfs")
                val entregasDePedido = vincularDoTipo(15, deliveryService)
                passo("entregasPedido")
                val resultado = SincronizacaoNotas(nfs.vinculadas, nfs.jaVinculadas, nfs.conflitos,
                    CarregamentoService.pedidosSemNota(id, linhasDaOrdem, todasAsNotas,
                        nfs.conflitos.map { 13 to it }.toSet() + entregasDePedido.conflitos.map { 15 to it }.toSet()),
                    retiradasPendentes)
                    .comEntregas(entregasVinculadas + entregasDePedido.vinculadas, entregasConflito + entregasDePedido.conflitos)
                if (resultado.vinculadas.isNotEmpty() || resultado.entregasVinculadas.isNotEmpty())
                    registrarAcao(id, nomeUsuario(auth), "Notas do SAP vinculadas: ${resultado.vinculadas.size} nota(s), ${resultado.entregasVinculadas.size} entrega(s)")
                passo("historico")
                ResponseEntity.ok(resultado)
                } finally {
                    logger.info("Carregamento $id - sincronizar-notas ${(System.nanoTime() - inicio) / 1_000_000}ms: ${passos.joinToString(", ")}")
                }
            }
        } catch (e: ContratoOcupadoException) {
            return carregamentoOcupado(e)
        } catch (e: Exception) {
            logger.error("Erro ao sincronizar notas do carregamento $id", e)
            return ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))
        } finally {
            sincronizandoNotas.unlock()
        }
    }

    /**
     * Retiradas de NF de venda futura da ordem que ainda faltam entregar, no formato das linhas de fatura do modal de
     * lote (OrderSales): DocEntry/DocNum da NF, BaseLine, ItemCode, Dscription, WarehouseCode, BaseType 13 e Quantity =
     * quantidade que FALTA (retirada menos o ja entregue). Vazio = nada pendente.
     */
    @GetMapping("/{id}/entregas-pendentes")
    fun entregasPendentes(@PathVariable id: Int): List<OrderSales> = carregamentoServico.faturasPendentesDaOrdem(id)

    @GetMapping("/notas/{idCarregamento}")
    fun getNotasByCarregamentos(@PathVariable idCarregamento: Int): List<Document> {
        val filter = Filter(mutableListOf(
            Predicate("U_faturadoOrdemCarregamento", idCarregamento, Condicao.EQUAL),
            Predicate(Cancelled.tNO, Condicao.EQUAL),
        ))
        return listOf(invoiceService, deliveryService)
            .map { it.getAll(Document::class.java,filter) }
            .flatMap { it }
            .sortedWith(compareBy(
                { it.docDate },
                { it.docObjectCode?.ordinal }
            ))
    }

    /** Pedidos da busca do carregamento, paginados por pedido (sap-odbc; ver CarregamentoService.searchPedidos). */
    @GetMapping("/search-pedidos")
    fun searchPedidos(@RequestParam("dataInicial", required = false) dataInicial: String?,
                      @RequestParam("dataFinal", required = false) dataFinal: String?,
                      @RequestParam("filial") filial: Int,
                      @RequestParam("localidade", required = false) localidadeFiltro: String?,
                      @RequestParam("vendedor", required = false) vendedor: Int?,
                      @RequestParam("cidade", required = false) cidade: String?,
                      @RequestParam("pagina", defaultValue = "0") pagina: Int,
                      @RequestParam("frete", required = false) frete: String?): ResponseEntity<Any> {
        localidadesDemais(localidadeFiltro)?.let { return it }
        // O handler global transforma qualquer excecao em 500: frete invalido responde 400 aqui.
        val sinaisFrete = CarregamentoService.sinaisFrete(frete)
            ?: return ResponseEntity.badRequest().body(mapOf("error" to "Filtro de frete inválido: use com, sem ou todos."))
        if (pagina < 0 || pagina > CarregamentoService.MAX_PAGINA)
            return ResponseEntity.badRequest().body(mapOf("error" to "Página inválida."))
        val (pedidos, temMais) = carregamentoServico.searchPedidos(dataInicial ?: "1900-01-01", dataFinal ?: "2100-12-31",
            filial, localidadeFiltro?.takeIf { it.isNotBlank() } ?: "%", vendedor, cidade, pagina, DOCUMENTOS_POR_PAGINA, sinaisFrete)
        return ResponseEntity.ok(PaginaDocumentos(pedidos, temMais))
    }

    /**
     * NF de venda futura com saldo, paginada por documento (os pedidos vem de /search-pedidos).
     * shortcut: o SAP devolve todas as linhas a cada pagina; a pagina so alivia a tela.
     */
    @GetMapping("/search-faturas")
    fun searchFaturas(@RequestParam("dataInicial", required = false) dataInicial: String?,
                      @RequestParam("dataFinal", required = false) dataFinal: String?,
                      @RequestParam("filial") filial: Int,
                      @RequestParam("localidade", required = false) localidadeFiltro: String?,
                      @RequestParam("vendedor", required = false) vendedor: Int?,
                      @RequestParam("cidade", required = false) cidade: String?,
                      @RequestParam("pagina", defaultValue = "0") pagina: Int): ResponseEntity<Any> {
        localidadesDemais(localidadeFiltro)?.let { return it }
        val linhas = carregamentoServico.searchFaturasReserva(dataInicial ?: "1900-01-01", dataFinal ?: "2100-12-31",
            filial, localidadeFiltro?.takeIf { it.isNotBlank() } ?: "%", vendedor)
            .filter { CarregamentoService.cidadeConfere(it.CityS, cidade) }
        val documentos = linhas.mapNotNull { it.DocEntry?.toIntOrNull() }.distinct().sorted()
        val daPagina = documentos.drop(pagina * DOCUMENTOS_POR_PAGINA).take(DOCUMENTOS_POR_PAGINA).toSet()
        return ResponseEntity.ok(PaginaDocumentos(linhas.filter { it.DocEntry?.toIntOrNull() in daPagina },
            documentos.size > (pagina + 1) * DOCUMENTOS_POR_PAGINA))
    }

    private fun localidadesDemais(filtro: String?): ResponseEntity<Any>? =
        if (CarregamentoService.localidadesDoFiltro(filtro).size > CarregamentoService.MAX_LOCALIDADES)
            ResponseEntity.badRequest().body(mapOf("error" to "Informe no maximo ${CarregamentoService.MAX_LOCALIDADES} localidades."))
        else null

    /**
     * A trava informa o total calculado pelo SAP depois de recusar o changeset inteiro. A repeticao so serve para acertar centavos: se esse
     * total nao e o de [totaisEsperados] (por pedido), o SAP calculou outra nota e ela nao sai.
     */
    internal fun enviarNotas(
        docEntry: Int,
        lote: BatchList,
        notas: List<Pair<OrderSales, Document>>,
        pixPagos: Map<Int, List<PixPagoDoPedido>>,
        totaisEsperados: Map<Int, BigDecimal> = emptyMap(),
        verificar: () -> Unit = {},
    ): List<BatchResponse> {
        val corrigidos = mutableSetOf<Int>()
        while (true) {
            verificar()
            try {
                return batchService.run(lote)
            } catch (recusa: BatchRecusadoException) {
                val mensagem = recusa.recusaAtomica?.takeIf { it.statusCode == 400 }?.errorMessage ?: throw recusa
                val exigido = CarregamentoService.valorExigidoPeloPix(mensagem)
                val (adiantamento, valor) = exigido ?: CarregamentoService.faltaReceberComPix(mensagem) ?: throw recusa
                val origem = CarregamentoService.localizarPix(adiantamento, pixPagos) ?: throw recusa
                val (pedido, _) = origem
                val nota = notas.singleOrNull { it.first.DocEntry?.toIntOrNull() == pedido }?.second ?: throw recusa
                if (pedido in corrigidos) throw recusa

                val pedidosDoLote = notas.mapNotNull { it.first.DocEntry?.toIntOrNull() }.distinct()
                val pixAtuais = try {
                    carregamentoServico.pixPagosPorPedido(pedidosDoLote)
                } catch (falha: Exception) {
                    recusa.addSuppressed(falha)
                    throw recusa
                }
                if (CarregamentoService.localizarPix(adiantamento, pixAtuais) != origem) throw recusa

                fun soma(abatimentos: List<DownPaymentsToDraw>?) = abatimentos.orEmpty().sumOf { it.grossAmountToDraw ?: BigDecimal.ZERO }
                // A trava antiga diz so o que faltou: o total da nota e isso mais o que ela ja abatia.
                val total = if (exigido != null) valor else soma(nota.downPaymentsToDraw) + valor
                totaisEsperados[pedido]?.let { esperado ->
                    if (CarregamentoService.totalInesperado(esperado, total, pixAtuais.getValue(pedido), nota, limitadoAoPix = exigido != null))
                        throw BatchRecusadoException(CarregamentoService.avisoTotalInesperado(descricaoPedido(notas.first { it.first.DocEntry?.toIntOrNull() == pedido }.first), esperado, total),
                            recusa.recusaAtomica).apply { initCause(recusa) }
                }
                val abatimentos = CarregamentoService.abatimentosDoPix(pixAtuais.getValue(pedido), total)
                // A nova exige o valor exato. A antiga aceita menos que o total quando os PIX se esgotam.
                if (exigido != null && soma(abatimentos).compareTo(total) != 0) throw recusa
                if (abatimentos.map { it.docEntry to it.grossAmountToDraw } ==
                    nota.downPaymentsToDraw.orEmpty().map { it.docEntry to it.grossAmountToDraw }) throw recusa

                nota.downPaymentsToDraw = abatimentos
                corrigidos.add(pedido)
                logger.warn("Carregamento $docEntry - PIX do pedido $pedido: repetindo changeset recusado com abatimento de R$ ${soma(abatimentos)}")
            }
        }
    }

    private fun descricaoPedido(pedido: OrderSales) = "Pedido ${pedido.docNum ?: pedido.DocEntry}"

    /** Recusa por regra de negocio: vira 400 {"mensagem"} em vez do 500 generico. */
    class RecusaDeNegocio(mensagem: String) : Exception(mensagem)
    /** Pedido que ainda espera o calculo do ICMS desonerado: 409, sem aviso no Telegram. */
    class IcmsPendente(mensagem: String) : Exception(mensagem)

    data class PaginaDocumentos(val content: List<OrderSales>, val temMais: Boolean)

    @GetMapping("/{id}/historico")
    fun historico(@PathVariable id: Int): List<Map<String, Any?>> = carregamentoServico.historico(id)

    @GetMapping("/notas-status/{idCarregamento}")
    fun statusNotas(@PathVariable idCarregamento: Int): List<Map<String, Any?>> =
        carregamentoServico.statusNotas(idCarregamento)

    @GetMapping("/danfes/{idCarregamento}")
    fun danfes(@PathVariable idCarregamento: Int): ResponseEntity<ByteArray> =
        ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("application/zip"))
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename("danfes-ordem-$idCarregamento.zip").build().toString())
            .body(carregamentoServico.danfes(idCarregamento))

    /** Gera na BankPlus os boletos que faltam nas NFs da ordem (entrega de venda futura nao tem boleto). */
    @PostMapping("/{id}/boletos")
    fun gerarBoletos(@PathVariable id: Int, auth: Authentication?): List<ResultadoBoleto> {
        val notas = CarregamentoBoletoService.notasComBoleto(getNotasByCarregamentos(id))
        val resultado = boletoService.gerar(id, notas)
        val conta = resultado.groupingBy { it.situacao }.eachCount()
        registrarAcao(id, nomeUsuario(auth), ("Boletos: ${conta[SituacaoBoleto.GERADO] ?: 0} nota(s) gerada(s), " +
            "${conta[SituacaoBoleto.JA_TINHA] ?: 0} já tinha(m), ${conta[SituacaoBoleto.JA_PAGA] ?: 0} já paga(s), ${conta[SituacaoBoleto.ERRO] ?: 0} com erro").take(254))
        return resultado
    }

    @GetMapping("/boletos/{idCarregamento}")
    fun boletos(@PathVariable idCarregamento: Int): ResponseEntity<ByteArray> =
        ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("application/zip"))
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename("boletos-ordem-$idCarregamento.zip").build().toString())
            .body(boletoService.zip(CarregamentoBoletoService.notasComBoleto(getNotasByCarregamentos(idCarregamento))))

    companion object {
        const val DOCUMENTOS_POR_PAGINA = 30
        /** Validade da anotacao durante o envio: so conta se esta instancia cair antes de saber o resultado. */
        private val PRAZO_ENVIO = Duration.ofMinutes(10)
        private const val FRETE_NAO_CONFERIDO = "Não foi possível conferir no SAP quanto do frete já foi cobrado. Nenhuma nota foi gerada; tente novamente em instantes."
        private val STATUS_FINAIS = setOf("Cancelado", "Fechado")
    }
}

// Todo 2 pedidos que tenha 3 itens ao total 1 dos itens está em ambos os pedidos.
// Todo Faturar 2 pedidos com produtos distintos, colocar um breakpoint no inicio do projeto, desativa o item do 2 pedido enquanto ta no breakpoint.
// Todo Objetivo é dar roolback em todos os pedidos tem que todos passar não apenas um.
