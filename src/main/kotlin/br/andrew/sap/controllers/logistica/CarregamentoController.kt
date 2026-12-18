package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.json.JacksonMappers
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
import java.math.BigDecimal
import java.util.Date
import br.andrew.sap.services.logistica.CarregamentoBoletoService
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.logistica.ConflitoDeVersaoException
import br.andrew.sap.services.logistica.LeituraNota
import br.andrew.sap.services.logistica.ResultadoBoleto
import br.andrew.sap.services.logistica.SincronizacaoNotas
import br.andrew.sap.services.logistica.SituacaoBoleto
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.base.DocumentLines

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
        val id = dto.ordemCarregamento.DocEntry ?: return salvar(dto, usuario)
        if (!gerandoNotas.add(id))
            throw Exception("A ordem $id esta gerando notas ou sendo salva; aguarde terminar.")
        try {
            return salvar(dto, usuario)
        } finally {
            gerandoNotas.remove(id)
        }
    }

    private fun salvar(dto: CarregamentoDto, usuario: String): Carregamento {
        //Retiradas de fatura so passam por salvarRetiradas, que valida saldo e substitui a colecao:
        //um PATCH comum faria MERGE e duplicaria linha.
        dto.ordemCarregamento.ORD_CRG_LINHACollection = null
        val isNewOrder = dto.ordemCarregamento.DocEntry == null
        //Ordem com nota emitida nao muda: um pedido incluido agora seria fechado sem nota pela
        //recuperacao de saveForAngular, e retirada nova nao teria entrega.
        if (!isNewOrder && getNotasByCarregamentos(dto.ordemCarregamento.DocEntry!!).isNotEmpty())
            throw Exception("A ordem ${dto.ordemCarregamento.DocEntry} ja tem notas geradas e nao pode ser alterada.")
        //Edicao: se o vinculo dos pedidos falhar, as retiradas voltam a ser as de antes.
        val atual = if (isNewOrder) null
            else carregamentoServico.getById(dto.ordemCarregamento.DocEntry.toString()).tryGetValue<Carregamento>()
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
        val pedidosParaAdicionar = dto.pedidos.filter { it !in vinculadosAtualmente }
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
        //Retiradas antes de vincular pedido: se o saldo da NF nao bastar, nenhum pedido fica preso
        //numa ordem que falhou (a busca so traz pedido sem U_ORD_CARREGAMENTO).
        //Sem retirada antes nem depois nao ha o que gravar: o PATCH com replace-collections e dispensavel.
        val retiradasPreparadas = if (dto.faturasReserva != null && (dto.faturasReserva.isNotEmpty() || retiradasAntes.orEmpty().isNotEmpty()))
            carregamentoServico.prepararRetiradas(dto.ordemCarregamento.DocEntry ?: 0, dto.faturasReserva) else null

        val ordemCriada = if(isNewOrder){
            carregamentoServico.save(dto.ordemCarregamento).tryGetValue<Carregamento>()
        }else{
            val id = dto.ordemCarregamento.DocEntry.toString()

            dto.ordemCarregamento.docEntryQuantity = null
            dto.ordemCarregamento.Weight1 = null

            carregamentoServico.update(dto.ordemCarregamento, id)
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

            val itensRemover = pedidosRemover.mapNotNull { order ->
                CarregamentoService.liberacaoDoPedido(order, comDestino)
                    ?.let { upd -> BatchItem(BatchMethod.PATCH, upd, pedidoVendaService, descricao = descricaoPedido(order)) }
            }

            if (retiradasPreparadas != null) {
                retiradasTentadas = true
                carregamentoServico.gravarRetiradas(ordemCriada.DocEntry!!, retiradasPreparadas)
            }

            if (itensAdicionar.isNotEmpty() || itensRemover.isNotEmpty())
                batchService.run(BatchList().also { lista -> (itensAdicionar + itensRemover).forEach { lista.add(it) } })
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

        return try {
            ResponseEntity.ok(carregamentoServico.cancelar(id, nomeUsuario(auth)))
        } catch (e: ConflitoDeVersaoException) {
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
        //Duplo clique ou duas abas: a segunda chamada leria "sem notas" antes de a primeira gravar.
        //shortcut: trava so nesta instancia; com mais de uma instancia atendendo a mesma tela, trocar
        //por uma transicao de status atomica no SAP.
        if (!gerandoNotas.add(docEntry))
            throw Exception("A ordem $docEntry esta gerando notas ou sendo salva; aguarde terminar.")
        try {
            return ResponseEntity.ok(gerarNotas(docEntry, lotesAgrupados, nomeUsuario(auth)))
        } catch (e: RecusaDeNegocio) {
            return ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))
        } finally {
            gerandoNotas.remove(docEntry)
        }
    }

    private fun gerarNotas(docEntry: Int, lotesAgrupados: List<BatchesGroupByItemCode>, usuario: String): List<BatchResponse> {
        //Nunca gerar de novo: uma NF de venda futura com saldo aceitaria uma segunda entrega. Se ja
        //existe nota/entrega da ordem (ex.: tentativa anterior que gravou e nao fechou), so fecha a
        //ordem e os pedidos dela.
        val jaGeradas = getNotasByCarregamentos(docEntry)
        //Depois de importar so parte das notas do SAP a ordem ainda tem pendencia: so fecha quando toda linha da ordem
        //esta coberta por NF/entrega ligada a ela (cobertura por linha, ver planoDeGeracao).
        val estado = if (jaGeradas.isEmpty()) null else carregamentoServico.getByIdComEtag(docEntry)
        val carregamentoAtual = estado?.first?.tryGetValue<Carregamento>()
        //So ordem Aberta gera entrega ou fecha: Fechada/Cancelada/Falhou nao pode voltar a andar por tela velha.
        if (carregamentoAtual != null && carregamentoAtual.U_Status != "Aberto")
            throw Exception("A ordem $docEntry esta ${carregamentoAtual.U_Status ?: "sem status"}; so uma ordem Aberta gera entregas ou fecha. Nada foi gerado.")
        //Recusa antes de gerar qualquer coisa: pedido ja faturado no SAP e ainda nao ligado manda importar; nota so parcial nao se gera.
        val plano = carregamentoServico.planoDeGeracao(docEntry)
        plano.recusa()?.let { throw RecusaDeNegocio(it) }
        val retiradasAtuais = carregamentoAtual?.retiradasDeFatura().orEmpty()
        val faltantes = if (carregamentoAtual == null) emptyList() else carregamentoServico.retiradasFaltantes(docEntry, retiradasAtuais)
        if (carregamentoAtual != null && plano.aGerar.isEmpty()) {
            //Todas as linhas ja cobertas: gera so as entregas que faltam, sem mexer nas notas que ja existem, e fecha.
            //shortcut: duas instancias podem gerar as mesmas entregas faltantes ao mesmo tempo (trava so local, como na
            //geracao normal); a segunda e recusada pelo saldo (OpenQty) da NF de venda futura.
            if (faltantes.isNotEmpty()) return gerarEntregasFaltantes(docEntry, lotesAgrupados, usuario, carregamentoAtual, faltantes, estado!!.second)
            //Nunca fecha pedido de venda neste caminho (retentativa depois de notas ja emitidas): so a ordem de carregamento.
            fecharOrdem(docEntry, usuario, "Fechada (as notas já existiam)")
            throw Exception("A ordem $docEntry ja tem notas geradas (${jaGeradas.mapNotNull { it.docNum }.distinct().joinToString()}). " +
                "Ela foi marcada como Fechada; confira na aba Notas Emitidas.")
        }
        //Daqui: ha linha a faturar (ordem nova, ou ordem com notas importadas e linhas ainda sem nota).
        if (carregamentoAtual != null) CarregamentoService.validarLotesDasEntregas(faltantes, lotesAgrupados)?.let { throw RecusaDeNegocio(it) }

        val docEntrys = carregamentoServico.docEntryPedido(docEntry).map { it.DocEntry }
        val pedidos = if (docEntrys.isEmpty()) emptyList()
            else pedidoVendaService.getAll(OrderSales::class.java, Filter("DocEntry", docEntrys, Condicao.IN))
        val carregamento = carregamentoServico.getById(docEntry.toString()).tryGetValue<Carregamento>()
        val aFaturar = CarregamentoService.pedidosParaFaturar(pedidos, docEntry, plano.aGerar)
        //Plano e leitura dos pedidos sao duas consultas: se a ordem mudou entre elas, nada e gerado.
        if (CarregamentoService.linhasForaDoLote(plano.aGerar, aFaturar).isNotEmpty()) throw RecusaDeNegocio(CarregamentoService.ORDEM_MUDOU)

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
        //Uma consulta para todos os pedidos da ordem; so quem tem PIX pago ganha abatimento na nota.
        val pixPagos = carregamentoServico.pixPagosPorPedido(pedidos.mapNotNull { it.DocEntry?.toIntOrNull() })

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
                p.documentAdditionalExpenses = pedido.documentAdditionalExpenses.toMutableList()
            }

            val documento = pedidoParaFaturar.toDocument(DocumentTypes.oInvoices, seqCodeValue)

            documento.AttachmentEntry = if (copiarAnexo) pedido.AttachmentEntry else SEM_ANEXO
            documento.getOrCreateTaxExtension().Vehicle = carregamento.U_placa
            documento.getOrCreateTaxExtension().Carrier = carregamento.U_transportadora
            documento.ClosingRemarks = "Motorista: ${carregamento.U_motorista}. Ordem: ${carregamento.DocEntry}"
            documento.U_faturadoOrdemCarregamento = docEntry
            CarregamentoService.copiarVendaFutura(pedido, documento)
            pixPagos[pedido.DocEntry?.toIntOrNull()]?.let { pix -> documento.downPaymentsToDraw = pix.map { CarregamentoService.abatimentoDoPix(it) } }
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
        val entregas = entregasEmLote(docEntry, carregamento, lotesAgrupados, if (carregamentoAtual == null) carregamento.retiradasDeFatura() else faltantes)
        if (CarregamentoService.nadaParaGerar(aFaturar.size, entregas.size))
            throw RecusaDeNegocio(CarregamentoService.NADA_PARA_FATURAR)
        entregas.forEach { invoiceBatchList.add(it) }

        val resposta = try {
            batchService.run(invoiceBatchList)
        } catch (original: Exception) {
            val descricaoDosPedidos = pedidos.mapNotNull { p -> p.DocEntry?.toIntOrNull()?.let { it to descricaoPedido(p) } }.toMap()
            val e = if (original is BatchRecusadoException)
                BatchRecusadoException(CarregamentoService.comPedidoDoPix(original.message ?: "", pixPagos, descricaoDosPedidos))
            else original
            logger.error("Erro ao finalizar notas do carregamento $docEntry: ${e.message}", e)
            registrarAcao(docEntry, usuario, acaoComErro("Geração de notas recusada", e))
            lotesParaFaturamento.forEach { (pedido, documento) ->
                val linhasDoCarregamento = aFaturar.firstOrNull { it.first === pedido }?.second.orEmpty()
                val payload = objectMapper.writeValueAsString(documento)
                logger.error(
                    "Carregamento $docEntry - Pedido ${pedido.docNum ?: pedido.docEntry} payload enviado ao SAP: $payload"
                )
                logger.error("Carregamento $docEntry - Pedido ${pedido.docNum ?: pedido.docEntry} linhas para faturamento: " +
                    linhasDoCarregamento.joinToString(" | ") { detalharLinhaLote(it) })
            }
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
        return resposta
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
                                       carregamento: Carregamento, faltantes: List<CarregamentoLinha>, etagLeitura: String?): List<BatchResponse> {
        CarregamentoService.validarLotesDasEntregas(faltantes, lotesAgrupados)?.let { throw RecusaDeNegocio(it) }
        val entregas = entregasEmLote(docEntry, carregamento, lotesAgrupados, faltantes)
        //shortcut: operacoes concorrentes (outro usuario/instancia) nao sao totalmente serializadas, como no original;
        //so o fechamento abaixo e condicional ao ETag lido no inicio.
        val resposta = try {
            batchService.run(BatchList().also { lista -> entregas.forEach { lista.add(it) } })
        } catch (e: Exception) {
            logger.error("Erro ao gerar entregas faltantes do carregamento $docEntry: ${e.message}", e)
            registrarAcao(docEntry, usuario, acaoComErro("Geração de entregas recusada", e))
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

    private val gerandoNotas = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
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

        //Fechar so com a ordem Aberta e a cobertura completa (so NF ja ligada a esta ordem conta): a tela pode estar velha.
        //A gravacao e condicional ao ETag da releitura: se a ordem mudar no meio, 400 pedindo para recarregar.
        if (payload["U_Status"] == "Fechado") {
            val ordem = id.toIntOrNull() ?: return ResponseEntity.badRequest().body(mapOf("mensagem" to "Ordem invalida."))
            val validacao = try { carregamentoServico.validarFechamento(ordem) } catch (e: Exception) {
                logger.error("Erro ao validar o fechamento do carregamento $id", e)
                return ResponseEntity.badRequest().body(mapOf("error" to e.message))
            }
            if (validacao.motivo != null) return ResponseEntity.badRequest().body(mapOf("mensagem" to validacao.motivo))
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
            carregamentoServico.update(payload + mapOf("U_usuario" to nomeUsuario(auth),
                "U_acao" to "Status alterado para ${payload["U_Status"] ?: "?"}"), id)
            return ResponseEntity.ok(mapOf("message" to "Status atualizado com sucesso."))
        } catch (e: Exception) {
            logger.error("Erro ao atualizar status para o carregamento $id", e)
            return ResponseEntity.badRequest().body(mapOf("error" to e.message))
        }
    }


    @PostMapping("/{id}/cancelar-pedidos")
    fun cancelarPedidos(@PathVariable id: String, @RequestBody request: Map<String, List<Int>>, auth: Authentication): ResponseEntity<Any> {
        if (auth !is User) {
            return ResponseEntity.noContent().build()
        }

        val docNums = request["pedidos"] ?: return ResponseEntity.badRequest().body(mapOf("error" to "Lista de DocNum não fornecida"))

        return try {
            carregamentoServico.cancelarPedidos(id.toInt(), docNums)
            ResponseEntity.ok(mapOf("message" to "Pedidos cancelados com sucesso"))
        } catch (e: Exception) {
            logger.error("Erro ao cancelar pedidos", e)
            ResponseEntity.badRequest().body(mapOf("error" to e.message))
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
            if (!gerandoNotas.add(id))
                return ResponseEntity.badRequest().body(mapOf("mensagem" to "A ordem $id esta gerando notas ou sendo salva; aguarde terminar."))
            try {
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
                return ResponseEntity.ok(resultado)
                } finally {
                    logger.info("Carregamento $id - sincronizar-notas ${(System.nanoTime() - inicio) / 1_000_000}ms: ${passos.joinToString(", ")}")
                }
            } finally {
                gerandoNotas.remove(id)
            }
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

    private fun descricaoPedido(pedido: OrderSales) = "Pedido ${pedido.docNum ?: pedido.DocEntry}"

    /** Recusa por regra de negocio: vira 400 {"mensagem"} em vez do 500 generico. */
    class RecusaDeNegocio(mensagem: String) : Exception(mensagem)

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
    }
}

// Todo 2 pedidos que tenha 3 itens ao total 1 dos itens está em ambos os pedidos.
// Todo Faturar 2 pedidos com produtos distintos, colocar um breakpoint no inicio do projeto, desativa o item do 2 pedido enquanto ta no breakpoint.
// Todo Objetivo é dar roolback em todos os pedidos tem que todos passar não apenas um.
