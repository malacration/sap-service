package br.andrew.sap.controllers.comercial


import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.comercial.emReais
import br.andrew.sap.controllers.documents.QuotationsController
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.futura.PedidoRetirada
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.model.dto.AutorizacaoPendenteDto
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.rastreio.EventoContratoDto
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.model.self.vendafutura.VincularDevolucao
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.services.comercial.SaldoItemContrato
import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.comercial.devolucao.DevolvidoPorNotaService
import br.andrew.sap.services.comercial.devolucao.EntregaContrato
import br.andrew.sap.services.comercial.ClasseAdiantamento
import br.andrew.sap.services.comercial.BaixaSpreadResultado
import br.andrew.sap.services.comercial.BaixaSpreadVendaFuturaService
import br.andrew.sap.services.comercial.EntregaPendenteBaixa
import br.andrew.sap.model.sap.partner.AddresType
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.ContratosListaService
import br.andrew.sap.services.comercial.FiltroContrato
import br.andrew.sap.services.comercial.FiltrosContratos
import br.andrew.sap.services.comercial.PaginaContratos
import br.andrew.sap.services.comercial.ResumoContrato
import br.andrew.sap.services.comercial.VendedorDaLista
import br.andrew.sap.services.odbc.OdbcException
import br.andrew.sap.services.comercial.EmissaoAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.ResultadoEmissaoAdiantamento
import br.andrew.sap.services.comercial.CondicaoPagamentoContratoService
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.comercial.PedidoRecusadoException
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.exigirSemTituloVencido
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.stock.ItemsService
import br.andrew.sap.model.transaction.TransactionCodeTypes
import JournalEntry
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.pricing.ComissaoService
import br.andrew.sap.model.impostos.ImpostosDesonerados
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.server.ResponseStatusException
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.util.concurrent.TimeoutException


@RestController
@RequestMapping("contrato-venda-futura")
class ContratoVendaFuturaController(
    val service : ContratoVendaFuturaService,
    val itemService: ItemsService,
    val invoiceService : InvoiceService,
    val creditNotesService: CreditNotesService,
    val comissaoService: ComissaoService,
    val adiantamentoService : DownPaymentService,
    val internalReconciliationsService: InternalReconciliationsService,
    val orderService : OrdersService,
    val batchService: BatchService,
    val estornoReclassificacaoService : EstornoReclassificacaoVendaFuturaService,
    val journalEntriesService : JournalEntriesService,
    val baixaSpreadService : BaixaSpreadVendaFuturaService,
    @Value("\${venda-futura.entrega:9}") val utilizacaoEntregaVendaFutura : Int,
    val cotacaoController : QuotationsController,
    val freteContratoService : FreteContratoService,
    val condicaoPagamentoContratoService : CondicaoPagamentoContratoService,
    val impostosDesonerados : ImpostosDesonerados){
    val logger = LoggerFactory.getLogger(ContratoVendaFuturaController::class.java)

    @Autowired lateinit var emissaoAdiantamento: EmissaoAdiantamentoVendaFuturaService
    @Autowired lateinit var conciliacaoDevolucaoEntrega: br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
    @Autowired lateinit var historico: HistoricoContratoService
    @Autowired lateinit var leitura: LeituraContratoVendaFutura
    @Autowired lateinit var lista: ContratosListaService
    @Autowired lateinit var leituras: br.andrew.sap.services.comercial.LeiturasContratoNoPrazo
    @Autowired lateinit var bloqueioDecisao: br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato
    @Autowired lateinit var devolvidoPorNota: DevolvidoPorNotaService
    @Autowired lateinit var retiradaComChave: RetiradaComChave
    /** Contado do comeco da requisicao: o proxy corta a resposta inteira em cerca de 1,6 s. */
    internal var prazoDevolvido: Duration = Duration.ofMillis(800)
    @Autowired lateinit var saldoContrato: br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService
    @Autowired lateinit var encerramentoContrato: br.andrew.sap.services.comercial.EncerramentoContratoService
    @Autowired lateinit var classificacaoAdiantamentos: br.andrew.sap.services.comercial.AdiantamentoContratoService
    @Autowired lateinit var statusContrato: br.andrew.sap.services.comercial.StatusContratoVendaFuturaService

    /** [status] um ou varios separados por virgula, ou "todos" = qualquer situacao; [filtros] = [FiltroContrato] que o contrato precisa atender, todos juntos. */
    @GetMapping("")
    fun get(
        auth : Authentication,
        @RequestParam(value = "status", defaultValue = "aberto") status : String,
        @RequestParam(value = "idContrato", defaultValue = "-1") idContrato : Int,
        @RequestParam(value = "filial", defaultValue = "-1") filial : Int,
        @RequestParam(value = "cliente", defaultValue = "-1") cliente : String,
        @RequestParam(value = "vendedor", required = false) vendedor : Int?,
        @RequestParam(value = "filtros", defaultValue = "") filtros : Set<FiltroContrato>,
            ): ResponseEntity<PaginaContratos> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        val situacao = try { ContratosListaService.statusPedidos(status) } catch (e: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Status inválido: $status")
        }
        val pedido = FiltrosContratos(situacao, idContrato, filial, cliente, vendedor, filtros)
        return ResponseEntity.ok(leituras.lista(auth, listOf(situacao?.sorted(), idContrato, filial, cliente, vendedor, filtros.sorted())) {
            naLista { lista.primeiraPagina(auth, pedido) }
        })
    }

    /** Opcoes do filtro de vendedor: vazia para quem so ve a propria carteira. */
    @GetMapping("/vendedores")
    fun vendedores(auth : Authentication): ResponseEntity<List<VendedorDaLista>> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        return ResponseEntity.ok(leituras.lista(auth, listOf("vendedores")) { naLista { lista.vendedores(auth) } })
    }

    /** Lista que nao foi lida nunca pode parecer vazia. O motivo tecnico fica no log do OdbcClient. */
    private fun <T> naLista(ler: () -> T): T = try { recusaDeNegocio(ler) } catch (e: OdbcException) {
        logger.error("Lista de contratos: o sap-odbc nao respondeu ({}) {}", e.codigo, e.detalhe.orEmpty())
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Não foi possível consultar os contratos agora. Tente novamente em instantes.", e)
    }

    @GetMapping("/{id}/produtos")
    fun getProdutos(@PathVariable id : Int, auth : Authentication): ResponseEntity<List<Item>> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        return ResponseEntity.ok(
            leituras.contrato("produtos", id, autorizar = { leitura.exigir(id, auth) }) { service.getById(id).tryGetValue<Contrato>().itens }
        )
    }

    @GetMapping("/{id}")
    fun get(@PathVariable id : String, auth : Authentication): ResponseEntity<Contrato> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        val numero = id.toIntOrNull() ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Contrato inválido: $id")
        return ResponseEntity.ok(leituras.contrato("contrato", numero, autorizar = { leitura.exigir(numero, auth) }) {
            condicaoPagamentoContratoService.preencheNome(service.getByIdComCabecalho(id)).semUsuarioPortal()
        })
    }

    /**
     * Historico do contrato (@AR_CF_EVENTO): quem ve o contrato. O login (as vezes o CPF) so aparece para admin.
     */
    @GetMapping("/{id}/historico")
    fun historico(@PathVariable id : Int, auth : Authentication): List<EventoContratoDto> {
        if (auth !is User)
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        // a leitura guardada e a do SAP, igual para todos; o que cada um ve sai dela em cada consulta
        return leituras.contrato("historico", id, autorizar = { sapLento { leitura.exigir(id, auth) } }) { sapLento { historico.listar(id) } }
            .map { EventoContratoDto.de(it, auth.isAdmin()) }
    }

    /** O SAP demorou alem do limite da propria leitura (logo depois de subir, por exemplo): a tela consulta de novo, em vez de um 500. */
    private fun <T> sapLento(ler: () -> T): T = try { ler() } catch (e: org.springframework.web.client.ResourceAccessException) {
        // so a demora: SAP que recusa a conexao continua sendo erro
        if (generateSequence<Throwable>(e) { it.cause }.none { it is java.net.SocketTimeoutException }) throw e
        logger.warn("Historico: o SAP demorou para responder", e)
        throw br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException()
    }

    /** Saldo de cada item, pela mesma conta que valida a retirada. Mesmo acesso do GET /{id}. Sem linha nenhuma = 404: vazio nao e saldo zero. */
    @GetMapping("/{id}/saldo")
    fun saldo(@PathVariable id : Int, auth : Authentication): ResponseEntity<List<SaldoItemContrato>> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        val itens = leituras.contrato("saldo", id, autorizar = { leitura.exigir(id, auth) }) { saldoContrato.paraTela(id) }
        if (itens.isEmpty())
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "O contrato $id não foi encontrado ou não tem itens.")
        return ResponseEntity.ok(itens)
    }

    /**
     * Total, entregue, a entregar e adiantamentos, pela consulta da lista. E o GET /{id} com ?resumo=1, e nao outra rota, para valer
     * exatamente o acesso de abrir o contrato: o vendedor_viewer tem as rotas uma a uma no rules.yml.
     */
    @GetMapping("/{id}", params = ["resumo"])
    fun resumo(@PathVariable id : Int, auth : Authentication): ResponseEntity<ResumoContrato> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        return ResponseEntity.ok(leituras.contrato("resumo", id, autorizar = { leitura.exigir(id, auth) }) { naLista { lista.resumo(id) } }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "O contrato $id não foi encontrado ou não tem itens."))
    }

    @PostMapping("/nextlink")
    fun nextLink(@RequestBody link : String, auth : Authentication): ResponseEntity<PaginaContratos> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        return ResponseEntity.ok(leituras.lista(auth, listOf(link)) { naLista { lista.proximaPagina(auth, link) } })
    }

    @GetMapping("/entregas/{idContrato}")
    fun entregas(@PathVariable idContrato: Int, auth: Authentication): List<EntregaContrato> =
        leituras.contrato("entregas", idContrato, autorizar = { leitura.exigir(idContrato, auth) }) { lerEntregas(idContrato) }

    private fun lerEntregas(idContrato: Int): List<EntregaContrato> {
        // sem esta leitura, ou com ela lenta, a aba continua: a emissao da devolucao confere a quantidade de novo
        val devolvidos = Leitura {
            try { devolvidoPorNota.consultar(idContrato) } catch (e: Exception) {
                logger.error("Entregas do contrato [{}]: quantidade ja devolvida por nota nao lida", idContrato, e)
                emptyMap()
            }
        }
        val documentos = statusContrato.entregas(idContrato)
        val porNota = try { devolvidos.lerAte(prazoDevolvido) } catch (e: TimeoutException) {
            logger.warn("Entregas do contrato [{}]: a leitura da quantidade ja devolvida por nota passou de {} ms", idContrato, prazoDevolvido.toMillis())
            emptyMap()
        }
        return documentos.map { EntregaContrato(it, if (it.docObjectCode == DocumentTypes.oInvoices) porNota[it.docEntry] else null) }
    }

    @PostMapping("pedido-retirada")
    fun pedidoRetirada(@RequestBody pedidoRetirada : PedidoRetirada, auth : Authentication) : ResponseEntity<Any> =
        travaContrato.executar(pedidoRetirada.docEntryVendaFutura) { verificar ->
        val contrato = service.get(Filter(
            Predicate("DocEntry",pedidoRetirada.docEntryVendaFutura,Condicao.EQUAL)
        )).tryGetValues<Contrato>().firstOrNull()
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "O contrato não foi encontrado.")
        val usuario = AcessoContratoVendaFutura.exigirMovimentacao(contrato, auth)
        // antes das conferencias: a retirada repetida ja consumiu o saldo e seria recusada por ele
        val criada = retiradaComChave.executar(pedidoRetirada, usuario) { gravando ->
            criarRetirada(contrato, pedidoRetirada, auth, verificar, gravando)
        }
        if (criada.nova) registrarRetirada(contrato, criada.resposta.body)
        criada.resposta
    }

    private fun criarRetirada(contrato: Contrato, pedidoRetirada: PedidoRetirada, auth: Authentication,
                              verificar: () -> Unit, gravando: () -> Unit): ResponseEntity<Any> {
        recusaDeNegocio {
            bloqueioDecisao.exigirLiberado(contrato.DocEntry!!)
            saldoContrato.exigirAtivo(contrato, verificar)
            saldoContrato.validarRetirada(contrato, pedidoRetirada.itensRetirada)
            service.exigirSemTituloVencido(contrato)
        }
        // A retirada pode ser lancada antes de os boletos do contrato existirem: quem barra e o
        // faturamento - a SBO_SP_VALIDACAO_VENDA_FUTURA (sap-sql) recusa a nota de entrega de contrato
        // sem adiantamento. Sem boleto a cotacao vence hoje e a observacao nao cita numero.
        // So os adiantamentos validos (nem cancelados nem devolvidos pela troca/devolucao) e o vencimento mais
        // distante entre eles; sem a classificacao (dado inconsistente no SAP), segue como antes.
        val validos = try {
            classificacaoAdiantamentos.classificar(contrato.DocEntry!!)
                .filter { it.classe() != ClasseAdiantamento.CANCELADO && it.classe() != ClasseAdiantamento.DEVOLVIDO }
                .map { it.DocEntry }.toSet()
        } catch (e: Exception) { null }
        val boletos = adiantamentoService.getByContratoVendaFutura(contrato.DocEntry!!)
            .filter { it.Cancelled != Cancelled.tYES && (validos == null || it.docEntry in validos) }
            .sortedBy { it.DocDueDate }
        val vencimento = boletos.lastOrNull()?.DocDueDate ?: CarimboPortal.hoje().toString()
        val numerosBoletos = if (boletos.isEmpty()) listOf()
            else adiantamentoService.getOurNumbersByContratoVendaFutura(contrato.DocEntry!!, validos)
        val enderecoValidado = recusaDeNegocio { validaRegiaoDaEntrega(contrato, pedidoRetirada.shipToCode) }
        val orderSales = orderService.getById(contrato.U_orderDocEntry).tryGetValue<OrderSales>()
        val cotacao = pedidoRetirada.parse(contrato,utilizacaoEntregaVendaFutura,vencimento,orderSales,numerosBoletos,
            entregasFaturadas(contrato.DocEntry!!), enderecoValidado)
        verificar()
        return cotacaoController.saveForAngularSobTrava(cotacao, auth) { verificar(); gravando() }
    }

    private fun registrarRetirada(contrato: Contrato, corpo: Any?) {
        if (corpo is Document)
            historico.registrar(contrato.DocEntry, TipoEventoContrato.RETIRADA_SOLICITADA,
                DocumentoEvento("OQUT", corpo.docEntry, corpo.docNum?.toIntOrNull()), valor = BigDecimal.valueOf(corpo.total()),
                detalhe = "Cotação de retirada ${corpo.docNum}")
        else if (corpo is AutorizacaoPendenteDto)
            historico.registrar(contrato.DocEntry, TipoEventoContrato.RETIRADA_SOLICITADA,
                detalhe = "Retirada retida para autorização ${corpo.autorizacaoId} (${corpo.motivo})")
    }

    /**
     * Recusa de regra como nas outras telas da venda futura: pedido invalido = 400, situacao do contrato ou do
     * cadastro = 409. So em volta do que roda antes de gravar a cotacao: depois dela um erro nao quer dizer "nada gravado".
     * Falha tecnica (ex.: consulta de inadimplencia nao publicada no SAP) nao e RecusaNegocio: sai 500 e alerta no Telegram.
     */
    private fun <T> recusaDeNegocio(bloco: () -> T): T = try {
        bloco()
    } catch (e: PedidoRecusadoException) {
        throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message, e)
    } catch (e: SituacaoRecusadaException) {
        throw ResponseStatusException(HttpStatus.CONFLICT, e.message, e)
    }

    /**
     * Notas de entrega e devolucoes ja emitidas do contrato - a base do rateio residual do frete
     * (ver PedidoRetirada.freteResidual). Precisa casar com o que a SBO_SP_VALIDACAO_VENDA_FUTURA
     * soma do lado do banco, senao a nota nova e barrada no faturamento: nota de entrega e so a
     * que tem U_entrega_vf = 1 (a de apropriacao de adiantamento nunca seta esse flag e fica de
     * fora), devolucao entra sem esse filtro e com sinal negativo. A devolucao que estorna
     * adiantamento e descartada no proprio freteResidual.
     */
    private fun entregasFaturadas(idContrato : Int) : List<Document> {
        val filter = Filter(
            Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL),
            Predicate("U_venda_futura", idContrato, Condicao.EQUAL))
        return invoiceService.getAll(Document::class.java, filter).filter { it.U_entrega_vf == 1 } +
            creditNotesService.getAll(Document::class.java, filter)
    }

    /**
     * Rota antiga, sincrona, que o front de producao ainda usa (o back sobe antes); sai na proxima versao. So o contrato sem
     * adiantamento em aberto. A nova, com as devolucoes, e POST {id}/encerrar.
     */
    @GetMapping("/encerrar/{docEntryVendaFutura}")
    fun encerrar(@PathVariable docEntryVendaFutura : Int, auth : Authentication) {
        AcessoContratoVendaFutura.exigirEncerramento(service, docEntryVendaFutura, auth)
        try {
            encerramentoContrato.executar(docEntryVendaFutura, LiberacaoContratoController.solicitante(auth), devolverAbertos = false)
        } catch (e: OperacaoNaoGravadaException) {
            // recusa por regra ou contrato ocupado nao e falha: sem isto o handler global responde 500 e alerta no Telegram
            if (e.cause is SituacaoRecusadaException || e.cause is ContratoOcupadoException) throw ResponseStatusException(HttpStatus.CONFLICT, e.message, e)
            throw e
        }
    }

    /**
     * Rota antiga ("Cancelar Conciliacao") que o front de producao ainda usa (o back sobe antes); sai na proxima versao.
     * Libera a nota para a devolucao feita no SAP. A nova, que emite a devolucao, e POST {contrato}/entregas/{nota}/devolucoes.
     */
    @GetMapping("/devolver/{docEntry}")
    fun devolver(@PathVariable docEntry : Int, auth : Authentication): List<RecomNum> {
        val nota = invoiceService.getById(docEntry).tryGetValue<Invoice>()
        AcessoContratoVendaFutura.exigirCancelamentoConciliacao(service, nota, auth)
        val contrato = nota.U_venda_futura?.takeIf { it > 0 } ?: return cancelarConciliacao(docEntry, nota) { }
        // Sob a trava e relendo a nota: uma devolucao do portal que terminasse no meio deixaria so a conciliacao dela com a nota,
        // e era essa que seria cancelada. Ocupado = 409.
        return travaContrato.executar(contrato) { verificar ->
            val atual = invoiceService.getById(docEntry).tryGetValue<Invoice>()
            if (atual.U_venda_futura != contrato)
                throw Exception("A nota mudou de contrato; a conciliação não foi cancelada. Tente novamente. [$docEntry]")
            cancelarConciliacao(docEntry, atual, verificar)
        }
    }

    private fun cancelarConciliacao(docEntry: Int, nota: Invoice, verificar: () -> Unit): List<RecomNum> {
        // Na nota ja devolvida, marcada ou nao, a unica conciliacao pode ser a dela com a devolucao: cancelar deixaria as duas em
        // aberto no cliente. Marcada sem devolucao nenhuma = a marca entrou e o cancelamento abaixo falhou: o novo pedido continua.
        val marcada = nota.U_vf_estornada == 1
        if (devolvida(docEntry, nota.U_venda_futura, marcada))
            throw Exception((if (marcada) "A nota já está marcada como devolvida" else "A nota já tem devolução") +
                "; a conciliação não foi cancelada. [$docEntry]")
        val recomNums = internalReconciliationsService.reconciliacaoByDocument(docEntry,13)
        if(recomNums.isEmpty())
            throw Exception("Não existe conciliação para o documento, proceda com a devolução no SAP! [$docEntry]")
        if(recomNums.size != 1)
            throw Exception("Não pode existir mais de uma reconciliação para esse documento! [$docEntry]")
        verificar()
        invoiceService.update("{ \"U_conciliar_automatico\" : \"0\", \"U_vf_estornada\" : \"1\"}",docEntry.toString())
        verificar()
        internalReconciliationsService
            .serviceCancel("{ \"InternalReconciliationParams\": { \"ReconNum\": \"${recomNums.first().ReconNum}\"} }")
        return recomNums
    }

    /**
     * Ha devolucao ativa copiada da nota, ou ela esta conciliada com uma devolucao. A marcada para tambem com qualquer conciliacao
     * que nao seja a reclassificacao, e com devolucao sem documento base no contrato: pode ser a desta nota, ainda nao conciliada
     * com ela. Sem a marca isso nao vale, porque a devolucao avulsa de outra nota impediria o primeiro pedido.
     */
    private fun devolvida(nota: Int, contrato: Int?, marcada: Boolean): Boolean =
        conciliacaoDevolucaoEntrega.temDevolucaoAtiva(nota) ||
        (marcada && contrato != null && contrato > 0 && conciliacaoDevolucaoEntrega.temDevolucaoSemBase(contrato)) ||
        internalReconciliationsService.contrapartidasReconciliacao(nota, DocumentTypes.oInvoices.value)
            .any { if (marcada) it != DocumentTypes.oJournalEntries.value else it == DocumentTypes.oCreditNotes.value }

    data class BaixaComSpreadRequest(val spread: Double)

    // A regra em rules.yml (/contrato-venda-futura/** GET) e ampla demais pra restringir só
    // esses dois endpoints sem reescrever tudo que vendedor/vendedor_admin já usam por ali - por
    // isso a baixa com spread se protege aqui dentro, independente do rules.yml. É a mesma
    // mensagem que RoleBasedAuthorizationFilter usa quando barra por ali.
    private fun exigirAdmin(auth: Authentication) {
        if (auth !is User || "admin" !in auth.roles)
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
    }

    /**
     * Lista, para um contrato, as entregas já reclassificadas (VFET) mas ainda não conciliadas
     * (nunca viraram VFEC) — o que de fato precisa de baixa manual, com a diferença já calculada
     * para o usuário decidir o spread antes de confirmar. Não lança nada no SAP (somente leitura).
     */
    @GetMapping("/pendentes-baixa/{docEntryContrato}")
    fun pendentesBaixa(@PathVariable docEntryContrato : Int, auth : Authentication): List<EntregaPendenteBaixa> {
        exigirAdmin(auth)
        return leituras.contrato("pendentes-baixa", docEntryContrato) { baixaSpreadService.listarPendentes(docEntryContrato) }
    }

    /**
     * Baixa manual de uma entrega já reclassificada (VFET) cujo total ficou alguns centavos acima
     * dos adiantamentos disponíveis (arredondamento de impostos no faturamento). Aceita uma
     * tolerância em R$ (spread) e lança a diferença, quando existir, na conta de perda configurada
     * em venda-futura.conta-perda-spread. Ver plano em `venda-futura`.
     */
    @PostMapping("/baixar-com-spread/{docEntry}")
    fun baixarComSpread(@PathVariable docEntry : Int, @RequestBody body : BaixaComSpreadRequest, auth : Authentication): BaixaSpreadResultado {
        exigirAdmin(auth)
        val spread = BigDecimal.valueOf(body.spread).setScale(2, RoundingMode.HALF_UP)
        return baixaSpreadService.baixarComSpread(docEntry, spread, auth.name) { contrato -> recusaDeNegocio { bloqueioDecisao.exigirLiberado(contrato) } }.also {
            historico.registrar(it.ContratoDocEntry, TipoEventoContrato.SOBRA_BAIXADA,
                DocumentoEvento("OINV", docEntry, it.NotaDocNum?.toIntOrNull()), valor = it.Diferenca,
                detalhe = "Baixa manual com spread de ${spread.emReais()}" + (it.JdtNumAjuste?.let { jdt -> "; ajuste no lançamento $jdt" } ?: ""),
                chave = "SPREAD-OINV-$docEntry")
        }
    }

    /**
     * Vincula uma devolução avulsa (nota de crédito lançada solta no SAP B1) a um contrato de
     * venda futura e executa, de forma síncrona, todo o acerto financeiro:
     * cancela a conciliação da reclassificação da nota de saída, concilia o cliente
     * (nota de saída × devolução) e faz a reversão da reclassificação (VFDV + estorno de
     * adiantamento). Ver plano em `venda-futura`.
     */
    @PostMapping("/{docEntryContrato}/vincular-devolucao")
    fun vincularDevolucao(@PathVariable docEntryContrato : Int, @RequestBody body : VincularDevolucao) {
        // Sob a trava do contrato (a mesma do estorno() do schedule e da devolucao do portal): sem ela, o schedule
        // em outra instancia podia estornar a mesma devolucao ao mesmo tempo. Ocupado = 409.
        travaContrato.executar(docEntryContrato) { verificar -> vincularDevolucaoTravado(docEntryContrato, body, verificar) }
    }

    /** Contratos fora das rotinas ate a correcao ou a decisao: vincular por aqui mudaria o que a correcao espera encontrar. */
    @Autowired
    lateinit var listaCorrecao: br.andrew.sap.services.comercial.ListaCorrecaoPendencias

    /** Trava do contrato: obrigatoria, sem ela a aplicacao nao sobe. */
    @Autowired
    lateinit var travaContrato: br.andrew.sap.services.comercial.TravaContratoVendaFutura

    private class VinculoValidado(val contrato: Contrato, val devolucao: Invoice, val notaSaida: Invoice, val totalDev: BigDecimal,
                                  val devolucaoJaConciliada: Boolean, val reclassificacao: JournalEntry)

    /** So le. Toda recusa daqui e 400 (dado informado) ou 409 (situacao no SAP): a tela sabe que nada foi gravado. */
    private fun validarVinculoDevolucao(docEntryContrato : Int, body : VincularDevolucao): VinculoValidado {
        val contrato = service.getById(docEntryContrato).tryGetValue<Contrato>()
        val achadas = creditNotesService.get(Filter(
            Predicate("DocNum", body.devolucaoDocNum, Condicao.EQUAL),
            Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL)
        )).tryGetValues<Invoice>()
        // o numero se repete entre series: vale a do cliente do contrato
        val doCliente = achadas.filter { it.CardCode == contrato.U_cardCode }
        if (doCliente.size > 1)
            throw SituacaoRecusadaException("O cliente tem mais de uma devolução com o número ${body.devolucaoDocNum}; faça o vínculo no SAP")
        val devolucaoResolvida = doCliente.firstOrNull() ?: achadas.firstOrNull()
            ?: throw PedidoRecusadoException("Devolução com DocNum ${body.devolucaoDocNum} não encontrada")
        // GET único garante as linhas completas (BaseType/BaseEntry) para amarrar a devolução à nota.
        val devolucao = creditNotesService.getById(devolucaoResolvida.docEntry ?: -1).tryGetValue<Invoice>()
        val notaSaida = invoiceService.getById(body.notaSaidaDocEntry).tryGetValue<Invoice>()

        // ---- Validações (nenhuma postagem é feita antes de todas passarem) ----
        if(devolucao.CardCode != contrato.U_cardCode || notaSaida.CardCode != contrato.U_cardCode)
            throw PedidoRecusadoException("A devolução e/ou a nota de saída não são do mesmo cliente do contrato")
        if(devolucao.getBPL_IDAssignedToInvoice() != notaSaida.getBPL_IDAssignedToInvoice())
            throw PedidoRecusadoException("A devolução e a nota de saída são de filiais diferentes")
        if(notaSaida.U_venda_futura != contrato.DocEntry)
            throw PedidoRecusadoException("A nota de saída informada não pertence a este contrato")

        // A devolução tem que ser avulsa (sem contrato) ou já ser deste contrato (reprocessamento).
        // Se já pertence a OUTRO contrato, o passo 3 a desvincularia dele — barra aqui.
        val vfDevolucao = devolucao.U_venda_futura
        if(vfDevolucao != null && vfDevolucao != 0 && vfDevolucao != contrato.DocEntry)
            throw SituacaoRecusadaException("A devolução ${devolucao.docNum} já está vinculada a outro contrato de venda futura ($vfDevolucao)")

        // A devolução tem que corresponder à NOTA selecionada — não apenas conter itens que
        // existem no contrato. Com duas entregas de mesmo item/total, checar só o contrato
        // permitiria vincular a devolução de uma entrega à outra. (A nota já foi validada como
        // pertencente ao contrato acima, então isto também garante itens dentro do contrato.)
        val basesDaDevolucao = devolucao.DocumentLines
            .filter { it.BaseType == DocumentTypes.oInvoices.value }
            .mapNotNull { it.BaseEntry }
            .toSet()
        if(basesDaDevolucao.isNotEmpty()) {
            // Devolução copiada de nota(s) de saída: a base tem que ser exatamente a nota selecionada.
            if(basesDaDevolucao != setOf(notaSaida.docEntry))
                throw PedidoRecusadoException("A devolução ${devolucao.docNum} não foi gerada a partir da nota de saída selecionada")
        } else {
            // Sem documento base: valida item + quantidade linha a linha contra a própria nota.
            val qtdNota = notaSaida.DocumentLines
                .filter { it.ItemCode != null }
                .groupBy { it.ItemCode!! }
                .mapValues { (_, ls) -> ls.sumOf { BigDecimal(it.Quantity.replace(',', '.')) } }
            devolucao.DocumentLines
                .filter { it.ItemCode != null }
                .groupBy { it.ItemCode!! }
                .forEach { (item, ls) ->
                    val qDev = ls.sumOf { BigDecimal(it.Quantity.replace(',', '.')) }
                    if(qDev.compareTo(qtdNota[item] ?: BigDecimal.ZERO) > 0)
                        throw PedidoRecusadoException("A devolução ${devolucao.docNum} tem item/quantidade que não confere com a " +
                            "nota de saída selecionada (item $item)")
                }
        }

        val totalDev = BigDecimal(devolucao.DocTotal ?: throw SituacaoRecusadaException("Devolução sem total"))
            .setScale(2, RoundingMode.HALF_UP)
        val totalNota = BigDecimal(notaSaida.DocTotal ?: throw SituacaoRecusadaException("Nota de saída sem total"))
            .setScale(2, RoundingMode.HALF_UP)
        if(totalDev.compareTo(totalNota) != 0)
            throw PedidoRecusadoException("O total da devolução ($totalDev) não bate com a nota de saída informada ($totalNota)")

        // Idempotência mestre: o flag U_vf_estornada só é setado no fim do fluxo (passo 7).
        // Se já está 1, a operação foi concluída antes (ou a nota foi liberada por outro fluxo)
        // — não reprocessa.
        if(notaSaida.U_vf_estornada == 1)
            throw SituacaoRecusadaException("A nota de saída ${notaSaida.docNum} já foi estornada/vinculada a uma devolução")

        // "Já conciliada" precisa ser o PAR EXATO (esta devolução × esta nota), não apenas o
        // tipo do documento — senão uma devolução conciliada com outra fatura seria tratada
        // como reprocessamento e o passo 5 (conciliação nota × devolução) seria pulado
        // indevidamente.
        val devolucaoJaConciliada = internalReconciliationsService.reconciliacaoEntre(
            devolucao.docEntry ?: -1, DocumentTypes.oCreditNotes.value,
            notaSaida.docEntry ?: -1, DocumentTypes.oInvoices.value).isNotEmpty()

        // A devolução avulsa deve estar aberta ou — em reprocessamento — conciliada exatamente
        // com ESTA nota. Conciliada com qualquer OUTRO documento é a devolução errada: barra
        // antes de qualquer lançamento.
        val devolucaoTemConciliacao = internalReconciliationsService
            .contrapartidasReconciliacao(devolucao.docEntry ?: -1, DocumentTypes.oCreditNotes.value)
            .isNotEmpty()
        if(devolucaoTemConciliacao && !devolucaoJaConciliada)
            throw SituacaoRecusadaException("A devolução ${devolucao.docNum} já está conciliada com outro documento; " +
                "não pode ser vinculada a esta nota")

        // Estado da nota: só aberta (sem conciliação) ou conciliada com reclassificação (30).
        // Se já estiver conciliada com uma devolução (14) que NÃO seja esta, é provável
        // cancelamento em duplicidade.
        val notaContrapartidas = internalReconciliationsService
            .contrapartidasReconciliacao(notaSaida.docEntry ?: -1, DocumentTypes.oInvoices.value)
        if(notaContrapartidas.contains(DocumentTypes.oCreditNotes.value) && !devolucaoJaConciliada)
            throw SituacaoRecusadaException("A nota de saída já está conciliada com uma devolução (provável cancelamento em duplicidade)")

        // A nota só deve estar conciliada com a reclassificação (lançamento contábil, 30) e/ou,
        // em reprocessamento, com esta devolução (14). Qualquer outra conciliação ativa
        // (ex.: pagamento) é estado inesperado: barra aqui para não desfazer, mais adiante,
        // vínculos financeiros não relacionados.
        val tiposEsperados = setOf(DocumentTypes.oJournalEntries.value, DocumentTypes.oCreditNotes.value)
        val tiposInesperados = notaContrapartidas.filter { it !in tiposEsperados }
        if(tiposInesperados.isNotEmpty())
            throw SituacaoRecusadaException("A nota de saída possui conciliações não esperadas (tipos ${tiposInesperados.joinToString()}); " +
                "resolva no SAP antes de vincular a devolução")

        // Reclassificação já apropriada (adiantamento consumido, transcode VFEC): cenário mais
        // complexo, tratado à parte. Barra antes de qualquer lançamento para não sujar a contabilidade.
        if(estornoReclassificacaoService.apropriacoes(listOf(notaSaida.docEntry ?: -1)).isNotEmpty())
            throw SituacaoRecusadaException("A reclassificação desta nota já teve o adiantamento apropriado; " +
                "faça o acerto dessa devolução manualmente no SAP por enquanto")

        // A reversão (passo 6.1) depende da reclassificação inicial (VFET/VFEC) da nota. Se a
        // nota está aberta e nunca foi reclassificada, não há o que reverter. Localiza aqui,
        // ainda na validação, para falhar ANTES de qualquer lançamento — do contrário o
        // vínculo, a conciliação do cliente e o VFDV já teriam sido postados sem rollback.
        // So a reclassificacao ATIVA (nao estornada) e unica serve: a sanitizacao estorna o VFET e o VFEC
        // juntos, e escolher pelo transcode pegaria o lancamento ja estornado e postaria um VFDV contra a
        // redutora do cliente. VFEC ativo sem apropriacao ativa e estado inconsistente: tambem para.
        val ativa = try { conciliacaoDevolucaoEntrega.reclassificacaoComLegado(notaSaida) } catch (e: IllegalStateException) {
            throw SituacaoRecusadaException("A nota de saída ${notaSaida.docNum} não possui uma única reclassificação (VFET) ativa a reverter; " +
                "confira no SAP (ela pode ter sido sanitizada)")
        }
        if (ativa.apropriada)
            throw SituacaoRecusadaException("A nota de saída ${notaSaida.docNum} tem reclassificação VFEC ativa sem apropriação ativa; " +
                "resolva no SAP antes de vincular a devolução")
        val reclassificacao = journalEntriesService
            .getAll(JournalEntry::class.java, Filter(Predicate("Reference", notaSaida.docNum ?: "", Condicao.EQUAL)))
            .firstOrNull { it.JdtNum == ativa.transId }
            ?: throw SituacaoRecusadaException("A reclassificação ativa ${ativa.transId} da nota ${notaSaida.docNum} não foi encontrada")
        return VinculoValidado(contrato, devolucao, notaSaida, totalDev, devolucaoJaConciliada, reclassificacao)
    }

    private fun vincularDevolucaoTravado(docEntryContrato : Int, body : VincularDevolucao, verificar: () -> Unit) {
        val validado = recusaDeNegocio {
            if (listaCorrecao.contemContratoSemEsperar(docEntryContrato)) throw SituacaoRecusadaException(EM_CORRECAO)
            validarVinculoDevolucao(docEntryContrato, body).also {
                if (listaCorrecao.contemDevolucaoSemEsperar(it.devolucao.docEntry!!)) throw SituacaoRecusadaException(EM_CORRECAO)
            }
        }
        val contrato = validado.contrato
        val devolucao = validado.devolucao
        val notaSaida = validado.notaSaida
        val reclassificacao = validado.reclassificacao

        // ---- Execução (cada passo é idempotente: um retry após falha parcial é seguro) ----
        // Antes de cada um confere se a trava ainda é nossa: perdida, outra operação já pode estar gravando neste contrato.
        verificar()
        // Daqui em diante a trava perdida nao e mais "nada foi gravado" (409): repetir termina o que faltou.
        val conferirTrava = {
            try { verificar() } catch (e: ContratoOcupadoException) {
                throw VinculoInterrompidoException(e)
            }
        }
        // 3. Vincular a devolução ao contrato (pula se já vinculada).
        if(devolucao.U_venda_futura != contrato.DocEntry)
            creditNotesService.update("{\"U_venda_futura\": ${contrato.DocEntry}}", devolucao.docEntry.toString())

        // 4. Cancelar a conciliação da reclassificação — APENAS a reconciliação que liga esta
        // nota ao lançamento de reclassificação (VFET/VFEC). Não mexe em outras conciliações da
        // nota (ex.: pagamentos), para não desfazer vínculos financeiros não relacionados.
        // Idempotente: a query só traz reconciliações ativas, então uma já cancelada não volta.
        internalReconciliationsService.reconciliacaoEntre(
            notaSaida.docEntry ?: -1, DocumentTypes.oInvoices.value,
            reclassificacao.JdtNum ?: -1, DocumentTypes.oJournalEntries.value)
            .forEach {
                conferirTrava()
                internalReconciliationsService
                    .serviceCancel("{ \"InternalReconciliationParams\": { \"ReconNum\": \"${it.ReconNum}\"} }")
            }

        // Rebusca por DocEntry (GET único traz o documento completo) já no estado atual:
        // nota reaberta pelo passo 4 e devolução vinculada pelo passo 3. A devolução pode não
        // ter parcelas — nesse caso a reconciliação usa o documento inteiro (ver Document.getReconciliationRows).
        val notaSaidaConciliar = invoiceService.getById(notaSaida.docEntry ?: -1).tryGetValue<Invoice>()
        val devolucaoConciliar = creditNotesService.getById(devolucao.docEntry ?: -1).tryGetValue<Invoice>()

        conferirTrava()
        // 5. Conciliar o cliente (nota de saída × devolução) — pula se já conciliada.
        if(!validado.devolucaoJaConciliada)
            internalReconciliationsService.save(InternalReconciliationsBuilder(notaSaidaConciliar, devolucaoConciliar).build())

        // 6. Reverter a reclassificação (VFDV) + estorno do adiantamento. Idempotente:
        // saveOrRecouverReference recupera o VFDV pela Reference em vez de duplicar.
        conferirTrava()
        val vfdv = estornoReclassificacaoService.estornar(devolucaoConciliar, listOf(notaSaida.docEntry ?: -1))

        // 6.1. Conciliar a reclassificação inicial com o estorno (VFDV), na conta controle e na redutora do
        // cliente. Pelos saldos em aberto: numa nova tentativa só fecha a conta que faltou.
        conferirTrava()
        conciliacaoDevolucaoEntrega.conciliarEstorno(notaSaida.docEntry ?: -1, reclassificacao.JdtNum ?: -1,
            vfdv.JdtNum ?: throw Exception("O estorno da devolução ${devolucao.docNum} ficou sem número de lançamento"))

        // 7. Fechar o flag para o schedule estorno() não reprocessar e ocultar a nota na UI
        // (não pode mais ser estornada/selecionada, pois já recebeu esta devolução). Updates
        // idempotentes (setam o mesmo valor). U_vf_estornada só é setado aqui, no fim.
        conferirTrava()
        creditNotesService.update("{\"U_conciliar_automatico\": \"0\"}", devolucao.docEntry.toString())
        invoiceService.update("{\"U_vf_estornada\": \"1\"}", notaSaida.docEntry.toString())
        historico.registrar(contrato.DocEntry, TipoEventoContrato.DEVOLUCAO_VINCULADA,
            DocumentoEvento("ORIN", devolucao.docEntry, devolucao.docNum?.toIntOrNull()), valor = validado.totalDev,
            detalhe = "Devolução ${devolucao.docNum} da nota ${notaSaida.docNum}; estorno no lançamento ${vfdv.JdtNum}")
        // Reabre ja, sem esperar a proxima rodada do ConcluiContratosSchedule.
        try {
            statusContrato.reabrirSeEntregaDesfeita(docEntryContrato, motivo = "devolução ${devolucao.docNum} vinculada")
        } catch (e: Exception) {
            logger.warn("Contrato {}: status nao revisado apos vincular a devolucao {}", docEntryContrato, devolucao.docNum, e)
        }
    }

    /** Rota antiga, sincrona, que o front de producao ainda usa; sai na proxima versao. A nova e POST {id}/emissao-adiantamentos. */
    @GetMapping("/emitir-boletos/{docEntry}")
    fun emitirBoleto(
        @PathVariable docEntry: Int,
        @org.springframework.web.bind.annotation.RequestParam(required = false) valorConferido: java.math.BigDecimal? = null,
        auth: Authentication,
    ): ResultadoEmissaoAdiantamento {
        AcessoContratoVendaFutura.exigirEmissao(service, docEntry, auth)
        return emissaoAdiantamento.emitir(docEntry, valorConferido)
    }

    /**
     * A retirada pode sair para outro endereco do cliente, desde que caia na MESMA regiao de
     * frete do contrato - o valor foi negociado para aquele destino.
     *
     * A comparacao usa a regiao VIGENTE da filial, nao o U_RegiaoCode gravado (que e historico).
     * Como so existe uma regiao ativa por filial, "mesma regiao" e simplesmente ela cobrir as
     * duas localidades - a do contrato e a do endereco escolhido.
     *
     * Contrato legado, sem localidade, nao valida nada: a retirada dele confia no U_valorFrete
     * ja atribuido e segue funcionando como sempre funcionou.
     */
    private fun validaRegiaoDaEntrega(contrato: Contrato, shipToCode: String?): String? {
        //Contrato legado nao tem regiao negociada para violar: nao valida e nao resolve endereco
        //nenhum, para nao introduzir falha em retirada que funcionava antes.
        val localidadeContrato = contrato.U_Localidade ?: return shipToCode

        val endereco = freteContratoService.enderecoEntrega(
            contrato.U_cardCode, shipToCode, AddresType.bo_ShipTo, localidadeContrato)

        if(endereco.localidade != localidadeContrato){
            val regiao = freteContratoService.regiaoVigente(contrato.U_filial)
            if(!regiao.temLocalidade(endereco.localidade.toString()))
                throw PedidoRecusadoException(
                    "A entrega está indo para a localidade ${freteContratoService.descreve(endereco.localidade)}, " +
                    "fora da região ${regiao.Code} em que o frete deste contrato foi negociado " +
                    "(localidade ${freteContratoService.descreve(localidadeContrato)}). " +
                    "Escolha um endereço da mesma região ou renegocie o frete em um novo contrato.")
        }

        //Devolve o endereco VALIDADO para ir no shipToCode da cotacao. Sem isso, cliente antigo
        //que nao manda shipToCode fazia a validacao olhar o primeiro endereco da colecao enquanto
        //o SAP entregava no endereco padrao dele - podia recusar pela regiao errada, ou aceitar
        //com a entrega caindo fora da regiao negociada.
        return endereco.addressName
    }

    /**
     * Atribui a localidade de entrega a um contrato que nasceu sem ela (criado antes do frete por
     * regiao, ou com o endereco do pedido sem localidade cadastrada).
     *
     * E o caminho manual quando a troca nao consegue resolver a localidade sozinha pelo pedido
     * original: sem destino nao ha regiao, sem regiao nao ha frete novo.
     * A gravacao acontece fora do batch da troca de proposito - se a pessoa desistir da troca
     * depois, a localidade fica registrada mesmo assim, porque o destino do contrato e verdade
     * independente de a troca ter acontecido.
     */
    @PutMapping("{docEntry}/localidade")
    fun atribuiLocalidade(@PathVariable docEntry : Int,
                          @RequestParam(name = "localidade") localidade : Int,
                          auth : Authentication): Contrato =
        travaContrato.executar(docEntry) { verificar ->
        val contrato = service.getById(docEntry).tryGetValue<Contrato>()
        AcessoContratoVendaFutura.exigirMovimentacao(contrato, auth)
        //A localidade e definida uma vez so (decisao do usuario de 2026-12-21): o frete ja contratado saiu dela.
        if (contrato.U_Localidade == localidade) return@executar contrato.semUsuarioPortal()
        if (contrato.U_Localidade != null)
            throw ResponseStatusException(HttpStatus.CONFLICT, "O contrato já tem localidade definida e ela não pode ser trocada.")
        //Falha aqui se a regiao vigente nao cobrir a localidade: melhor recusar na atribuicao,
        //com a pessoa olhando, do que deixar a troca falhar depois com o mesmo motivo.
        freteContratoService.calcula(contrato.U_filial, localidade, contrato.quantidadeTotal())
        verificar()
        service.update(
            mapOf("U_Localidade" to localidade,
                  "U_RegiaoCode" to freteContratoService.regiaoVigente(contrato.U_filial).Code),
            docEntry.toString())
        service.getById(docEntry).tryGetValue<Contrato>().semUsuarioPortal()
    }

    // A troca (POST troca e troca/previa) mora no TrocaContratoController / TrocaContratoService.

    private companion object {
        const val EM_CORRECAO = "O contrato está em Correção de pendências: conclua a correção ou registre a decisão antes de vincular a devolução."
    }
}
