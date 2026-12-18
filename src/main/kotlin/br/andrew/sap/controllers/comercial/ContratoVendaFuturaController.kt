package br.andrew.sap.controllers.comercial


import br.andrew.sap.controllers.documents.QuotationsController
import br.andrew.sap.infrastructure.odata.*
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.sap.documents.DocumentStatus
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
import br.andrew.sap.services.rastreio.HistoricoContratoAcesso
import br.andrew.sap.services.rastreio.EventoContratoDto
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.self.vendafutura.VincularDevolucao
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.services.comercial.BaixaSpreadResultado
import br.andrew.sap.services.comercial.BaixaSpreadVendaFuturaService
import br.andrew.sap.services.comercial.EntregaPendenteBaixa
import br.andrew.sap.model.sap.partner.AddresType
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EmissaoAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.ResultadoEmissaoAdiantamento
import br.andrew.sap.services.comercial.CondicaoPagamentoContratoService
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.financeiro.RecomNum
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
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
import br.andrew.sap.services.comercial.devolucao.DevolucaoEntregaVendaFuturaService
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate


@RestController
@RequestMapping("contrato-venda-futura")
class ContratoVendaFuturaController(
    val service : ContratoVendaFuturaService,
    val pedidoService : OrdersService,
    val itemService: ItemsService,
    val invoiceService : InvoiceService,
    val creditNotesService: CreditNotesService,
    val comissaoService: ComissaoService,
    val adiantamentoService : DownPaymentService,
    val creditNoteService: CreditNotesService,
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
    @Autowired lateinit var devolucaoEntregaService: br.andrew.sap.services.comercial.devolucao.DevolucaoEntregaVendaFuturaService
    @Autowired lateinit var historico: HistoricoContratoService
    @Autowired lateinit var statusContrato: br.andrew.sap.services.comercial.StatusContratoVendaFuturaService

    @GetMapping("")
    fun get(
        auth : Authentication,
        @RequestParam(value = "status", defaultValue = "aberto") status : Status,
        @RequestParam(value = "idContrato", defaultValue = "-1") idContrato : Int,
        @RequestParam(value = "filial", defaultValue = "-1") filial : Int,
        @RequestParam(value = "cliente", defaultValue = "-1") cliente : String,
            ): ResponseEntity<NextLink<Contrato>> {
        if(auth !is User)
            return ResponseEntity.noContent().build()

        val resultado = service.getContratos(auth, status, idContrato, filial, cliente)?.tryGetNextValues<Contrato>()
        resultado?.let { condicaoPagamentoContratoService.preencheNomeAVista(it.content) }
        resultado?.content?.forEach { it.semUsuarioPortal() }
        return ResponseEntity.ok(resultado)
    }

    @GetMapping("/{id}/produtos")
    fun getProdutos(@PathVariable id : Int, auth : Authentication): ResponseEntity<List<Item>> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        return ResponseEntity.ok(
            service.getById(id).tryGetValue<Contrato>().itens
        )
    }

    @GetMapping("/{id}")
    //TODO fazer metodo de validacao de acesso, admin ou o vendedor
    fun get(@PathVariable id : String, auth : Authentication): ResponseEntity<Contrato> {
        if(auth !is User)
            return ResponseEntity.noContent().build()
        return ResponseEntity.ok(condicaoPagamentoContratoService.preencheNome(service.getByIdComCabecalho(id)).semUsuarioPortal())
    }

    /**
     * Historico do contrato (@AR_CF_EVENTO). Admin, ou na filial do contrato: vendedor_admin, papel vf_* ou o
     * vendedor do contrato (HistoricoContratoAcesso). O login (as vezes o CPF) so aparece para admin.
     * O GET /{id} continua sem essa conferencia (pendencia anotada no TODO dele).
     */
    @GetMapping("/{id}/historico")
    fun historico(@PathVariable id : Int, auth : Authentication): List<EventoContratoDto> {
        if (auth !is User)
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        val contrato = service.getById(id).tryGetValue<Contrato>()
        if (!HistoricoContratoAcesso.pode(auth, contrato))
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para ver o histórico deste contrato.")
        return historico.listar(id).map { EventoContratoDto.de(it, auth.isAdmin()) }
    }

    @PostMapping("/nextlink")
    fun nextLink(@RequestBody link : String, auth : Authentication): ResponseEntity<NextLink<Contrato>> {
        val nextLinkDto =
        return ResponseEntity.ok(
            service.next(link).tryGetNextValues<Contrato>()
                .also { condicaoPagamentoContratoService.preencheNomeAVista(it.content) }
                .also { it.content.forEach { contrato -> contrato.semUsuarioPortal() } }
        )
    }

    @GetMapping("/entregas/{idContrato}")
    fun entregas(@PathVariable idContrato: Int): List<Document> = statusContrato.entregas(idContrato)

    @PostMapping("pedido-retirada")
    fun pedidoRetirada(@RequestBody pedidoRetirada : PedidoRetirada, auth : Authentication) : ResponseEntity<Any> {
        val contrato = service.get(Filter(
            Predicate("DocEntry",pedidoRetirada.docEntryVendaFutura,Condicao.EQUAL)
        )).tryGetValues<Contrato>().firstOrNull() ?: throw  Exception("O contrato nao foi encontrado")
        if (service.temTituloVencidoNoContrato(contrato.U_cardCode, contrato.DocEntry!!))
            throw Exception("Retirada não permitida: o cliente possui título deste contrato vencido há mais de 3 dias.")
        // A retirada pode ser lancada antes de os boletos do contrato existirem: quem barra e o
        // faturamento - a SBO_SP_VALIDACAO_VENDA_FUTURA (sap-sql) recusa a nota de entrega de contrato
        // sem adiantamento. Sem boleto a cotacao vence hoje e a observacao nao cita numero.
        val boletos = adiantamentoService.getByContratoVendaFutura(contrato.DocEntry!!)
            .filter { it.Cancelled != Cancelled.tYES }
        val vencimento = boletos.lastOrNull()?.DocDueDate ?: LocalDate.now().toString()
        val numerosBoletos = if (boletos.isEmpty()) listOf()
            else adiantamentoService.getOurNumbersByContratoVendaFutura(contrato.DocEntry!!)
        val enderecoValidado = validaRegiaoDaEntrega(contrato, pedidoRetirada.shipToCode)
        val orderSales = orderService.getById(contrato.U_orderDocEntry).tryGetValue<OrderSales>()
        val cotacao = pedidoRetirada.parse(contrato,utilizacaoEntregaVendaFutura,vencimento,orderSales,numerosBoletos,
            entregasFaturadas(contrato.DocEntry!!), enderecoValidado)
        return cotacaoController.saveForAngular(cotacao,auth).also { resposta ->
            val corpo = resposta.body
            if (corpo is Document)
                historico.registrar(contrato.DocEntry, TipoEventoContrato.RETIRADA_SOLICITADA,
                    DocumentoEvento("OQUT", corpo.docEntry, corpo.docNum?.toIntOrNull()), valor = BigDecimal.valueOf(corpo.total()),
                    detalhe = "Cotacao de retirada ${corpo.docNum}")
            else if (corpo is AutorizacaoPendenteDto)
                historico.registrar(contrato.DocEntry, TipoEventoContrato.RETIRADA_SOLICITADA,
                    detalhe = "Retirada retida para autorizacao ${corpo.autorizacaoId} (${corpo.motivo})")
        }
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

    @GetMapping("/encerrar/{docEntryVendaFutura}")
    fun encerrar(@PathVariable docEntryVendaFutura : Int) {
        val docMarketing = Filter(
            Predicate("U_venda_futura",docEntryVendaFutura,Condicao.EQUAL),
            Predicate("DocumentStatus",DocumentStatus.bost_Open,Condicao.EQUAL)
        )
        val contrato = service.getById(docEntryVendaFutura).tryGetValue<Contrato>()

        val notas = invoiceService.get(docMarketing).tryGetValues<Invoice>()
        if(notas.size > 0)
            throw Exception("Existe entregas que não foram conciliadas.")

        val boletosEmAberto = adiantamentoService.getByContratoVendaFutura(docEntryVendaFutura)
            .filter { it.DocumentStatus == DocumentStatus.bost_Open }
        if(boletosEmAberto.size > 0)
            throw Exception("Existem adiantamentos em aberto")

        val adiantamentosPagos = adiantamentoService.adiantamentosAbertos(contrato.U_cardCode,docEntryVendaFutura)
        if(adiantamentosPagos.size > 0)
            throw Exception("Existe adiantamento pagos e não utilizado")

        service.update("{\"U_status\": \"cancelado\"}",docEntryVendaFutura.toString())
        historico.registrar(docEntryVendaFutura, TipoEventoContrato.CANCELADO,
            detalhe = "Situacao anterior: ${contrato.U_status}")
    }


    /**
     * Libera a nota para a devolucao feita no SAP: cancela so a conciliacao nota x reclassificacao
     * (VFET). Antes exigia uma unica conciliacao na nota e, na segunda devolucao, a conciliacao com a
     * primeira devolucao travava o fluxo. Ver DevolucaoEntregaVendaFuturaService.liberarParaDevolucao.
     */
    @PostMapping("/devolver/{docEntry}")
    fun devolver(@PathVariable docEntry : Int, auth: Authentication): List<RecomNum> {
        // muda estado (cancela a conciliacao, marca a nota e desliga a apropriacao automatica): POST e
        // o mesmo papel e filial do fluxo de devolucao do portal, nao o GET amplo de /contrato-venda-futura/**
        if (!DevolucaoEntregaVendaFuturaService.podeEmitir(auth))
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Cancelar a conciliacao para devolucao exige o papel ${DevolucaoEntregaVendaFuturaService.PAPEL}")
        return devolucaoEntregaService.liberarParaDevolucao(docEntry, auth as User)
    }

    data class BaixaComSpreadRequest(val spread: Double)

    // A regra em rules.yml (/contrato-venda-futura/** GET) e ampla demais pra restringir só
    // esses dois endpoints sem reescrever tudo que vendedor/vendedor_admin já usam por ali - por
    // isso a baixa com spread se protege aqui dentro, independente do rules.yml. É a mesma
    // mensagem que RoleBasedAuthorizationFilter usa quando barra por ali.
    private fun exigirAdmin(auth: Authentication) {
        if (auth !is User || "admin" !in auth.roles)
            throw Exception("Você não tem permissão para acessar este recurso.")
    }

    /**
     * Lista, para um contrato, as entregas já reclassificadas (VFET) mas ainda não conciliadas
     * (nunca viraram VFEC) — o que de fato precisa de baixa manual, com a diferença já calculada
     * para o usuário decidir o spread antes de confirmar. Não lança nada no SAP (somente leitura).
     */
    @GetMapping("/pendentes-baixa/{docEntryContrato}")
    fun pendentesBaixa(@PathVariable docEntryContrato : Int, auth : Authentication): List<EntregaPendenteBaixa> {
        exigirAdmin(auth)
        return baixaSpreadService.listarPendentes(docEntryContrato)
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
        return baixaSpreadService.baixarComSpread(docEntry, spread, auth.name).also {
            historico.registrar(it.ContratoDocEntry, TipoEventoContrato.SOBRA_BAIXADA,
                DocumentoEvento("OINV", docEntry, it.NotaDocNum?.toIntOrNull()), valor = it.Diferenca,
                detalhe = "Baixa manual com spread de R$ $spread" + (it.JdtNumAjuste?.let { jdt -> "; ajuste no lancamento $jdt" } ?: ""),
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
        val contrato = service.getById(docEntryContrato).tryGetValue<Contrato>()
        val devolucaoResolvida = creditNotesService.get(Filter(
            Predicate("DocNum", body.devolucaoDocNum, Condicao.EQUAL),
            Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL)
        )).tryGetValues<Invoice>().firstOrNull()
            ?: throw Exception("Devolução com DocNum ${body.devolucaoDocNum} não encontrada")
        // GET único garante as linhas completas (BaseType/BaseEntry) para amarrar a devolução à nota.
        val devolucao = creditNotesService.getById(devolucaoResolvida.docEntry ?: -1).tryGetValue<Invoice>()
        val notaSaida = invoiceService.getById(body.notaSaidaDocEntry).tryGetValue<Invoice>()

        // ---- Validações (nenhuma postagem é feita antes de todas passarem) ----
        if(devolucao.CardCode != contrato.U_cardCode || notaSaida.CardCode != contrato.U_cardCode)
            throw Exception("A devolução e/ou a nota de saída não são do mesmo cliente do contrato")
        if(devolucao.getBPL_IDAssignedToInvoice() != notaSaida.getBPL_IDAssignedToInvoice())
            throw Exception("A devolução e a nota de saída são de filiais diferentes")
        if(notaSaida.U_venda_futura != contrato.DocEntry)
            throw Exception("A nota de saída informada não pertence a este contrato")

        // A devolução tem que ser avulsa (sem contrato) ou já ser deste contrato (reprocessamento).
        // Se já pertence a OUTRO contrato, o passo 3 a desvincularia dele — barra aqui.
        val vfDevolucao = devolucao.U_venda_futura
        if(vfDevolucao != null && vfDevolucao != 0 && vfDevolucao != contrato.DocEntry)
            throw Exception("A devolução ${devolucao.docNum} já está vinculada a outro contrato de venda futura ($vfDevolucao)")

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
                throw Exception("A devolução ${devolucao.docNum} não foi gerada a partir da nota de saída selecionada")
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
                        throw Exception("A devolução ${devolucao.docNum} tem item/quantidade que não confere com a " +
                            "nota de saída selecionada (item $item)")
                }
        }

        val totalDev = BigDecimal(devolucao.DocTotal ?: throw Exception("Devolução sem total"))
            .setScale(2, RoundingMode.HALF_UP)
        val totalNota = BigDecimal(notaSaida.DocTotal ?: throw Exception("Nota de saída sem total"))
            .setScale(2, RoundingMode.HALF_UP)
        if(totalDev.compareTo(totalNota) != 0)
            throw Exception("O total da devolução ($totalDev) não bate com a nota de saída informada ($totalNota)")

        // Idempotência mestre: o flag U_vf_estornada só é setado no fim do fluxo (passo 7).
        // Se já está 1, a operação foi concluída antes (ou a nota foi liberada por outro fluxo)
        // — não reprocessa.
        if(notaSaida.U_vf_estornada == 1)
            throw Exception("A nota de saída ${notaSaida.docNum} já foi estornada/vinculada a uma devolução")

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
            throw Exception("A devolução ${devolucao.docNum} já está conciliada com outro documento; " +
                "não pode ser vinculada a esta nota")

        // Estado da nota: só aberta (sem conciliação) ou conciliada com reclassificação (30).
        // Se já estiver conciliada com uma devolução (14) que NÃO seja esta, é provável
        // cancelamento em duplicidade.
        val notaContrapartidas = internalReconciliationsService
            .contrapartidasReconciliacao(notaSaida.docEntry ?: -1, DocumentTypes.oInvoices.value)
        if(notaContrapartidas.contains(DocumentTypes.oCreditNotes.value) && !devolucaoJaConciliada)
            throw Exception("A nota de saída já está conciliada com uma devolução (provável cancelamento em duplicidade)")

        // A nota só deve estar conciliada com a reclassificação (lançamento contábil, 30) e/ou,
        // em reprocessamento, com esta devolução (14). Qualquer outra conciliação ativa
        // (ex.: pagamento) é estado inesperado: barra aqui para não desfazer, mais adiante,
        // vínculos financeiros não relacionados.
        val tiposEsperados = setOf(DocumentTypes.oJournalEntries.value, DocumentTypes.oCreditNotes.value)
        val tiposInesperados = notaContrapartidas.filter { it !in tiposEsperados }
        if(tiposInesperados.isNotEmpty())
            throw Exception("A nota de saída possui conciliações não esperadas (tipos ${tiposInesperados.joinToString()}); " +
                "resolva no SAP antes de vincular a devolução")

        // Reclassificação já apropriada (adiantamento consumido, transcode VFEC): cenário mais
        // complexo, tratado à parte. Barra antes de qualquer lançamento para não sujar a contabilidade.
        if(estornoReclassificacaoService.apropriacoes(listOf(notaSaida.docEntry ?: -1)).isNotEmpty())
            throw Exception("A reclassificação desta nota já teve o adiantamento apropriado; " +
                "faça o acerto dessa devolução manualmente no SAP por enquanto")

        // A reversão (passo 6.1) depende da reclassificação inicial (VFET/VFEC) da nota. Se a
        // nota está aberta e nunca foi reclassificada, não há o que reverter. Localiza aqui,
        // ainda na validação, para falhar ANTES de qualquer lançamento — do contrário o
        // vínculo, a conciliação do cliente e o VFDV já teriam sido postados sem rollback.
        val reclassificacao = journalEntriesService
            .getAll(JournalEntry::class.java, Filter(Predicate("Reference", notaSaida.docNum ?: "", Condicao.EQUAL)))
            .firstOrNull {
                it.TransactionCode == TransactionCodeTypes.VFET.toString() ||
                it.TransactionCode == TransactionCodeTypes.VFEC.toString()
            } ?: throw Exception("A nota de saída ${notaSaida.docNum} não possui reclassificação (VFET/VFEC) a reverter")

        // ---- Execução (cada passo é idempotente: um retry após falha parcial é seguro) ----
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
                internalReconciliationsService
                    .serviceCancel("{ \"InternalReconciliationParams\": { \"ReconNum\": \"${it.ReconNum}\"} }")
            }

        // Rebusca por DocEntry (GET único traz o documento completo) já no estado atual:
        // nota reaberta pelo passo 4 e devolução vinculada pelo passo 3. A devolução pode não
        // ter parcelas — nesse caso a reconciliação usa o documento inteiro (ver Document.getReconciliationRows).
        val notaSaidaConciliar = invoiceService.getById(notaSaida.docEntry ?: -1).tryGetValue<Invoice>()
        val devolucaoConciliar = creditNotesService.getById(devolucao.docEntry ?: -1).tryGetValue<Invoice>()

        // 5. Conciliar o cliente (nota de saída × devolução) — pula se já conciliada.
        if(!devolucaoJaConciliada)
            internalReconciliationsService.save(InternalReconciliationsBuilder(notaSaidaConciliar, devolucaoConciliar).build())

        // 6. Reverter a reclassificação (VFDV) + estorno do adiantamento. Idempotente:
        // saveOrRecouverReference recupera o VFDV pela Reference em vez de duplicar.
        val vfdv = estornoReclassificacaoService.estornar(devolucaoConciliar, listOf(notaSaida.docEntry ?: -1))

        // 6.1. Conciliar a reclassificação inicial com o estorno (VFDV). Pula se a reclassificação
        // já está conciliada com outro lançamento contábil — que, após o passo 4, só pode ser o VFDV.
        val reclassJaConciliadaComVfdv = internalReconciliationsService
            .contrapartidasReconciliacao(reclassificacao.JdtNum ?: -1, DocumentTypes.oJournalEntries.value)
            .contains(DocumentTypes.oJournalEntries.value)
        if(!reclassJaConciliadaComVfdv)
            internalReconciliationsService.save(InternalReconciliationsBuilder(reclassificacao, vfdv).build())

        // 7. Fechar o flag para o schedule estorno() não reprocessar e ocultar a nota na UI
        // (não pode mais ser estornada/selecionada, pois já recebeu esta devolução). Updates
        // idempotentes (setam o mesmo valor). U_vf_estornada só é setado aqui, no fim.
        creditNotesService.update("{\"U_conciliar_automatico\": \"0\"}", devolucao.docEntry.toString())
        invoiceService.update("{\"U_vf_estornada\": \"1\"}", notaSaida.docEntry.toString())
        historico.registrar(contrato.DocEntry, TipoEventoContrato.DEVOLUCAO_VINCULADA,
            DocumentoEvento("ORIN", devolucao.docEntry, devolucao.docNum?.toIntOrNull()), valor = totalDev,
            detalhe = "Devolucao ${devolucao.docNum} da nota ${notaSaida.docNum}; estorno no lancamento ${vfdv.JdtNum}")
        // A ORIN feita no SAP costuma ser mais antiga que a ultima alteracao do contrato, e o schedule
        // (contratos-para-reabrir.sql) so olha devolucao posterior a ela: sem isto o contrato ficava concluido.
        try {
            statusContrato.reabrirSeEntregaDesfeita(docEntryContrato, motivo = "devolucao ${devolucao.docNum} vinculada")
        } catch (e: Exception) {
            logger.warn("Contrato {}: status nao revisado apos vincular a devolucao {}", docEntryContrato, devolucao.docNum, e)
        }
    }

    @GetMapping("/emitir-boletos/{docEntry}")
    fun emitirBoleto(@PathVariable docEntry : Int): ResultadoEmissaoAdiantamento =
        emissaoAdiantamento.emitir(docEntry)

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
            contrato.U_cardCode, shipToCode, AddresType.bo_ShipTo)

        if(endereco.localidade != localidadeContrato){
            val regiao = freteContratoService.regiaoVigente(contrato.U_filial)
            if(!regiao.temLocalidade(endereco.localidade.toString()))
                throw Exception(
                    "A entrega esta indo para a localidade ${freteContratoService.descreve(endereco.localidade)}, " +
                    "fora da regiao ${regiao.Code} em que o frete deste contrato foi negociado " +
                    "(localidade ${freteContratoService.descreve(localidadeContrato)}). " +
                    "Escolha um endereco da mesma regiao ou renegocie o frete em um novo contrato.")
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
                          @RequestParam(name = "localidade") localidade : Int): Contrato {
        val contrato = service.getById(docEntry).tryGetValue<Contrato>()
        //Falha aqui se a regiao vigente nao cobrir a localidade: melhor recusar na atribuicao,
        //com a pessoa olhando, do que deixar a troca falhar depois com o mesmo motivo.
        freteContratoService.calcula(contrato.U_filial, localidade, contrato.quantidadeTotal())
        service.update(
            mapOf("U_Localidade" to localidade,
                  "U_RegiaoCode" to freteContratoService.regiaoVigente(contrato.U_filial).Code),
            docEntry.toString())
        return service.getById(docEntry).tryGetValue<Contrato>().semUsuarioPortal()
    }

    /**
     * Preenche a condicao de pagamento de contrato criado antes desse campo, a partir do pedido
     * original. O front so dispara: o valor e resolvido aqui, nunca recebido. Idempotente.
     */
    @PostMapping("{docEntry}/condicao-pagamento/sanitizar")
    fun sanitizaCondicaoPagamento(@PathVariable docEntry : Int): Contrato {
        return condicaoPagamentoContratoService.let { it.preencheNome(it.sanitiza(docEntry)) }.semUsuarioPortal()
    }

    // A troca (POST troca e troca/previa) mora no TrocaContratoController / TrocaContratoService.
}
