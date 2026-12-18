package br.andrew.sap.services.comercial.troca

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.partner.AddresType
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.model.self.vendafutura.PreviaEsperada
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.self.vendafutura.TipoFrete
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.AdiantamentoContrato
import br.andrew.sap.services.comercial.AdiantamentoContratoService
import br.andrew.sap.services.comercial.ClasseAdiantamento
import br.andrew.sap.services.comercial.CondicaoPagamentoContratoService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.model.sistema.LiberacaoDesconto
import br.andrew.sap.services.pricing.ComissaoService
import br.andrew.sap.services.pricing.LiberacaoDescontoService
import br.andrew.sap.services.security.liberacao.Liberacao
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import br.andrew.sap.services.security.liberacao.LiberacaoIndisponivelException
import br.andrew.sap.services.security.liberacao.LiberacaoNecessariaException
import br.andrew.sap.services.security.liberacao.RegraLiberacaoContrato
import br.andrew.sap.services.security.liberacao.Solicitante
import br.andrew.sap.services.stock.ItemsService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.format.DateTimeFormatter

data class BoletoTroca(
    val docEntry: Int?,
    val docNum: Int?,
    val valor: BigDecimal,
    val vencimento: String?,
    val vencimentoOriginal: String? = null,
)

data class SaldoFreteTroca(val freteResidual: BigDecimal, val quantidadeResidual: BigDecimal, val porUnidade: BigDecimal?)

/** Resultado da troca sem gravar: o que a tela mostra antes de confirmar e o que o POST grava. */
data class PreviaTroca(
    val contrato: Int,
    val tipoFrete: String,
    val quantidadeAtual: BigDecimal,
    val quantidadeNova: BigDecimal,
    val quantidadeAdicionada: BigDecimal,
    val quantidadeRemovida: BigDecimal,
    val produtosAtual: BigDecimal,
    val produtosNovo: BigDecimal,
    val diferencaProdutos: BigDecimal,
    val freteAtual: BigDecimal,
    val freteNovo: BigDecimal,
    val diferencaFrete: BigDecimal,
    val saldoFrete: SaldoFreteTroca,
    val freteRemovido: ParteFrete?,
    val freteAdicionado: ParteFrete?,
    /** Diferenca de produtos + diferenca de frete = valor do boleto (positivo) ou do abatimento (negativo). */
    val diferencaTotal: BigDecimal,
    val boletosCancelar: List<BoletoTroca>,
    val boletosEmitir: List<BoletoTroca>,
    val liberacoesNecessarias: List<String>,
    val liberacoesFaltantes: List<String>,
    val erros: List<String>,
    val avisos: List<String>,
    /** Regiao e localidade do frete (so contrato de entrega). */
    val localFrete: LocalFrete? = null,
    /** Hash do plano sem os valores em dinheiro (ver TrocaContratoService.assinatura). Volta na confirmacao. */
    val assinatura: String = "",
) {
    val podeConfirmar: Boolean get() = erros.isEmpty() && liberacoesFaltantes.isEmpty()
}

/** A troca recalculada na gravacao nao bate com a previa que o vendedor confirmou. */
class PreviaDivergenteException(val motivo: String, val previa: PreviaTroca) : RuntimeException(
    "Os valores da troca mudaram desde a previa ($motivo). Revise a previa e confirme de novo.")

class PlanoTroca(
    val contrato: Contrato,
    val previa: PreviaTroca,
    val regras: Set<RegraLiberacaoContrato>,
    val batch: BatchList?,
    val detalhes: Map<RegraLiberacaoContrato, String>,
)

/**
 * Troca de produtos do contrato de venda futura.
 *
 * planejar() faz tudo sem gravar (a previa da tela usa o mesmo caminho do POST, entao o que a tela
 * mostra e o que sera gravado). executar() trava o contrato, replaneja dentro da trava, reserva as
 * liberacoes, grava num unico batch e so entao consome as liberacoes.
 */
@Service
class TrocaContratoService(
    private val contratoService: ContratoVendaFuturaService,
    private val orderService: OrdersService,
    private val invoiceService: InvoiceService,
    private val creditNotesService: CreditNotesService,
    private val itemService: ItemsService,
    private val comissaoService: ComissaoService,
    private val freteContratoService: FreteContratoService,
    private val condicaoPagamentoContratoService: CondicaoPagamentoContratoService,
    private val adiantamentoService: DownPaymentService,
    private val classificacaoAdiantamentos: AdiantamentoContratoService,
    private val liberacaoService: LiberacaoContratoService,
    private val trava: TravaContratoVendaFutura,
    private val batchService: BatchService,
    private val descontoTroca: DescontoTrocaService,
    private val liberacaoDesconto: LiberacaoDescontoService,
    private val vencimentosOriginais: VencimentosOriginaisService,
) {
    private val log = LoggerFactory.getLogger(TrocaContratoService::class.java)
    internal var clock: Clock = Clock.systemDefaultZone()

    /** Historico do contrato (@AR_CF_EVENTO): uma chamada, so depois do batch confirmado pelo SAP. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: br.andrew.sap.services.rastreio.HistoricoContratoService? = null

    fun previa(pedido: PedidoTroca, solicitante: Solicitante): PreviaTroca = planejar(pedido, solicitante).previa

    fun executar(pedido: PedidoTroca, solicitante: Solicitante): List<BatchResponse> {
        val id = pedido.docEntry.trim().toIntOrNull() ?: throw IllegalArgumentException("Contrato invalido: ${pedido.docEntry}")
        return trava.executar(id) { verificar ->
            val plano = planejar(pedido, solicitante)
            if (plano.previa.erros.isNotEmpty())
                throw IllegalStateException(plano.previa.erros.joinToString(" "))
            if (plano.previa.liberacoesFaltantes.isNotEmpty())
                throw LiberacaoNecessariaException(plano.previa.liberacoesFaltantes.map { RegraLiberacaoContrato.exigir(it) }.toSet())
            // antes de reservar as liberacoes: recusada aqui, nenhum nonce fica preso
            divergencia(plano.previa, pedido.previaEsperada)?.let { throw PreviaDivergenteException(it, plano.previa) }
            val batch = plano.batch ?: throw IllegalStateException("Troca sem gravacao montada")
            liberacaoService.executar(id, solicitante, pedido.liberacoes, plano.regras, detalhes = { plano.detalhes }) { _ ->
                verificar()
                log.info("Enviando ao sap a troca do contrato {} (frete {} -> {}, diferenca {})",
                    id, plano.previa.freteAtual, plano.previa.freteNovo, plano.previa.diferencaTotal)
                batchService.run(batch).also { historico?.registrarTroca(plano.previa, pedido, it) }
            }
        }
    }

    fun planejar(pedidoRecebido: PedidoTroca, solicitante: Solicitante): PlanoTroca {
        // o plano so ve quantidades validas: com erro de quantidade a previa sai bloqueada, sem 500
        val errosQuantidade = mutableListOf<String>()
        val pedido = quantidadesValidas(pedidoRecebido, errosQuantidade)
        val contrato = contratoService.getById(pedido.docEntry).tryGetValue<Contrato>()
        val id = contrato.DocEntry ?: throw IllegalStateException("Contrato sem DocEntry")
        val erros = mutableListOf<String>()
        val avisos = mutableListOf<String>()
        val regras = mutableSetOf<RegraLiberacaoContrato>()
        val detalhes = mutableMapOf<RegraLiberacaoContrato, String>()

        if (contrato.U_status != Status.aberto)
            erros += "So contrato aberto pode ser trocado (situacao atual: ${contrato.U_status})."
        if (pedidoRecebido.itemSaida.isEmpty() && pedidoRecebido.itemRecebido.isEmpty())
            erros += "Informe os itens que saem e/ou entram na troca."
        erros += errosQuantidade
        if (orderService.getByContrato(contrato).size > 0)
            erros += "Existe entregas programadas para esse contrato, cancele elas para realizar a troca!"

        val tipo = tipoFrete(contrato, erros)
        val entregas = entregasFaturadas(id)
        val saldo = FreteResidualContrato.saldo(contrato.U_valorFrete, contrato.quantidadeTotal(), entregas)
        validaQuantidadeEntregue(contrato, pedido, entregas, erros)

        if (pedido.itemRecebido.isNotEmpty())
            capturar(erros) { condicaoPagamentoContratoService.validaPrecosDaTroca(contrato, pedido) }

        val quantidadeAtual = BigDecimal(contrato.quantidadeTotal().toString())
        val produtosAtual = contrato.totalProdutos().setScale(2, RoundingMode.HALF_UP)
        val freteAtual = BigDecimal(contrato.U_valorFrete.toString()).setScale(2, RoundingMode.HALF_UP)
        val totalAtual = contrato.total()
        val adicionada = pedido.itemRecebido.fold(BigDecimal.ZERO) { acc, it -> acc.add(quantidade(it.Quantity)!!) }
        val removida = pedido.itemSaida.fold(BigDecimal.ZERO) { acc, it -> acc.add(BigDecimal(it.quantidade.toString())) }

        val descontos = descontoTroca.verificar(contrato, pedido)
        if (descontos.acimaDoLimite.isNotEmpty()) regras += RegraLiberacaoContrato.DESCONTO_CONTRATO

        capturar(erros) { contrato.troca(pedido, itemService, comissaoService) }
        // contrato sem linha nao e reducao, e cancelamento: e o PUT omitiria a colecao vazia
        // (@JsonInclude NON_EMPTY), deixando no SAP os itens antigos com o frete e os adiantamentos novos
        if (contrato.itens.isEmpty() && pedido.itemSaida.isNotEmpty())
            erros += "Nao e possivel remover todos os produtos do contrato pela troca. Para desistir do contrato inteiro, " +
                "devolva os adiantamentos em aberto e use \"Cancelar Contrato\"."

        val frete = FreteTroca.calcular(EntradaFreteTroca(
            tipo = tipo,
            freteAtual = freteAtual,
            quantidadeAtual = quantidadeAtual,
            quantidadeAdicionada = adicionada,
            quantidadeRemovida = removida,
            saldo = saldo,
            freteManualPorUnidade = pedido.freteManualPorUnidade?.let { BigDecimal(it.toString()) },
            tabela = { referencia -> freteContratoService.freteUnitario(contrato.U_filial, garanteLocalidade(contrato), referencia) },
        ))
        erros += frete.erros
        avisos += frete.avisos
        contrato.U_valorFrete = frete.freteNovo.toDouble()
        if (frete.exigeLiberacaoFrete) {
            regras += RegraLiberacaoContrato.FRETE_TROCA
            frete.adicionado?.let { detalhes[RegraLiberacaoContrato.FRETE_TROCA] =
                "frete digitado R$ ${it.porUnidade}/un x ${it.quantidade} = R$ ${it.total}" }
        }

        if (contratoService.temTituloVencidoNoContrato(contrato.U_cardCode, id)) {
            regras += RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO
            avisos += "O contrato tem adiantamento vencido: a troca precisa de liberacao de inadimplencia."
        }

        val disponiveis = try {
            liberacaoService.disponiveis(id, solicitante.chave, pedido.liberacoes)
        } catch (e: LiberacaoIndisponivelException) {
            if (!pedido.liberacoes.isNullOrEmpty()) avisos += e.message ?: "Liberacao indisponivel"
            emptyMap()
        }

        // frete digitado: so vale o valor que o liberador aprovou no codigo
        if (frete.exigeLiberacaoFrete) disponiveis[RegraLiberacaoContrato.FRETE_TROCA]?.let { lib ->
            val digitado = pedido.freteManualPorUnidade?.let { BigDecimal(it.toString()) }
            val aprovado = lib.frete
            if (aprovado == null)
                erros += "A liberacao de frete nao tem o valor aprovado: peca ao liberador um novo codigo com o frete por unidade."
            else if (digitado == null || digitado.compareTo(aprovado) != 0)
                erros += "O frete digitado (R$ ${digitado ?: "-"}/un) difere do aprovado na liberacao (R$ ${aprovado.stripTrailingZeros().toPlainString()}/un)."
        }

        descontos.acimaDoLimite.forEach { erros += descontos.erroComLiberacao(it, disponiveis[RegraLiberacaoContrato.DESCONTO_CONTRATO]) ?: return@forEach }
        if (descontos.acimaDoLimite.isNotEmpty()) {
            avisos += descontos.avisos()
            detalhes[RegraLiberacaoContrato.DESCONTO_CONTRATO] = descontos.detalhe()
        }

        val diferencaTotal = contrato.total().subtract(totalAtual).setScale(2, RoundingMode.HALF_UP)
        val cancelar = mutableListOf<Document>()
        val emitir = mutableListOf<Document>()
        val previaCancelar = mutableListOf<BoletoTroca>()
        val previaEmitir = mutableListOf<BoletoTroca>()
        if (erros.isEmpty())
            planejaBoletos(contrato, diferencaTotal, disponiveis[RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO],
                regras, erros, avisos, detalhes, cancelar, emitir, previaCancelar, previaEmitir)

        val faltantes = regras.filterNot { disponiveis.containsKey(it) }
        val previa = PreviaTroca(
            contrato = id,
            tipoFrete = tipo.name,
            quantidadeAtual = quantidadeAtual,
            quantidadeNova = BigDecimal(contrato.quantidadeTotal().toString()),
            quantidadeAdicionada = adicionada,
            quantidadeRemovida = removida,
            produtosAtual = produtosAtual,
            produtosNovo = contrato.totalProdutos().setScale(2, RoundingMode.HALF_UP),
            diferencaProdutos = contrato.totalProdutos().setScale(2, RoundingMode.HALF_UP).subtract(produtosAtual),
            freteAtual = freteAtual,
            freteNovo = frete.freteNovo.setScale(2, RoundingMode.HALF_UP),
            diferencaFrete = frete.freteNovo.subtract(freteAtual).setScale(2, RoundingMode.HALF_UP),
            saldoFrete = SaldoFreteTroca(saldo.freteResidual, saldo.quantidadeResidual, saldo.porUnidade()),
            freteRemovido = frete.removido,
            freteAdicionado = frete.adicionado,
            diferencaTotal = diferencaTotal,
            boletosCancelar = previaCancelar,
            boletosEmitir = previaEmitir,
            liberacoesNecessarias = regras.map { it.name }.sorted(),
            liberacoesFaltantes = faltantes.map { it.name }.sorted(),
            erros = erros.distinct(),
            avisos = avisos.distinct(),
            localFrete = if (tipo == TipoFrete.ENTREGA) localFrete(contrato, frete.adicionado?.tabela) else null,
        ).let { it.copy(assinatura = assinatura(contrato, it)) }
        val batch = if (previa.podeConfirmar) BatchList().also { b ->
            b.add(BatchMethod.PUT, contrato, contratoService)
            cancelar.forEach {
                b.add(BatchMethod.PATCH, DownPaymentUnsetVendaFutura(it), adiantamentoService)
                b.add(BatchMethod.POST, adiantamentoService.devolucaoAdiantamentoVendaFutura(it), creditNotesService)
            }
            emitir.forEach { b.add(BatchMethod.POST, it, adiantamentoService) }
            registroDesconto(contrato, descontos, disponiveis[RegraLiberacaoContrato.DESCONTO_CONTRATO], solicitante)
                ?.let { b.add(BatchMethod.POST, it, liberacaoDesconto) }
        } else null
        return PlanoTroca(contrato, previa, regras, batch, detalhes)
    }

    /**
     * Auditoria da liberacao de desconto (@LIB_DESCONTO), no mesmo batch: so existe se a troca gravou.
     * Liberado por = quem gerou o codigo (registrado na emissao do OTP).
     */
    private fun registroDesconto(contrato: Contrato, descontos: DescontosTroca, liberacao: Liberacao?,
                                 solicitante: Solicitante): LiberacaoDesconto? {
        if (descontos.acimaDoLimite.isEmpty() || liberacao == null) return null
        return liberacaoDesconto.montar(
            regra = RegraLiberacaoContrato.DESCONTO_CONTRATO.name,
            tipoDoc = "CONTRATO_VF",
            docEntry = contrato.DocEntry,
            cardCode = contrato.U_cardCode,
            filial = contrato.U_filial.toString(),
            liberadoPor = LiberacaoDescontoService.Pessoa(liberacao.geradoPorId, liberacao.geradoPorNome),
            solicitante = LiberacaoDescontoService.Pessoa(solicitante.id, solicitante.nome),
            itens = descontos.acimaDoLimite,
            tetoLiberado = liberacao.limite,
        )
    }

    /**
     * Diferenca positiva: boleto complementar com o vencimento do ultimo boleto EM ABERTO do contrato,
     * se ainda nao venceu; sem boleto em aberto (todos pagos) ou com ele ja vencido, pela condicao de
     * pagamento a partir de hoje. O complemento nunca exige liberacao de inadimplencia nem leva
     * U_vencimento_original: divida real do contrato ja exige a liberacao pelo titulo vencido.
     * Diferenca negativa: devolve boletos em aberto SEM pagamento (classe ABERTO) ate cobrir o
     * abatimento e emite o residual, com o U_vencimento_original mais antigo dos devolvidos (renegociacao
     * anterior) ou o vencimento deles quando a troca precisa de nova data. Boleto pago ou parcialmente pago nunca e devolvido pela troca.
     * Contrato sem boleto valido nao gera nem devolve nada: o saldo sai em "Emitir boletos".
     */
    private fun planejaBoletos(contrato: Contrato, diferenca: BigDecimal, inadimplencia: Liberacao?,
                               regras: MutableSet<RegraLiberacaoContrato>, erros: MutableList<String>,
                               avisos: MutableList<String>, detalhes: MutableMap<RegraLiberacaoContrato, String>,
                               cancelar: MutableList<Document>, emitir: MutableList<Document>,
                               previaCancelar: MutableList<BoletoTroca>, previaEmitir: MutableList<BoletoTroca>) {
        if (diferenca.abs() < CENTAVO) return
        val id = contrato.DocEntry!!
        val classificados = classificacaoAdiantamentos.classificar(id)
        val validos = classificados.filter { it.classe() != ClasseAdiantamento.CANCELADO && it.classe() != ClasseAdiantamento.DEVOLVIDO }
        if (validos.isEmpty()) {
            avisos += if (diferenca.signum() > 0)
                "O contrato ainda nao tem adiantamento valido: a diferenca de R$ $diferenca fica para \"Gerar adiantamentos\"."
            else "O contrato ainda nao tem adiantamento valido: nada a devolver, \"Gerar adiantamentos\" ja usa o novo total."
            return
        }
        val hoje = LocalDate.now(clock)

        if (diferenca.signum() > 0) {
            // referencia so de adiantamento ainda em aberto: com os pagos (contrato quitado meses
            // depois da assinatura) a data do passado exigia liberacao de inadimplencia sem divida
            // nenhuma e o boleto novo ja nascia "vencido" pela U_vencimento_original
            val emAberto = classificados.filter {
                (it.classe() == ClasseAdiantamento.ABERTO || it.classe() == ClasseAdiantamento.PARCIAL) && it.DocStatus == "O"
            }
            val referencia = emAberto.maxOfOrNull { data(it.DocDueDate) }
            if (referencia == null || referencia.isBefore(hoje)) {
                // contrato sem condicao e sem pedido de origem (ou falha ao ler a condicao) vira erro da
                // previa, nao 500
                capturar(erros) {
                    adiantamentoService.vencimentosPelaCondicao(contrato, diferenca, hoje).forEach { parcela ->
                        val venc = VencimentoTroca(parcela.dueDate, null, exigeLiberacao = false)
                        emitir += novoBoleto(contrato, parcela.value, venc)
                        previaEmitir += BoletoTroca(null, null, parcela.value, parcela.dueDate.toString(), null)
                    }
                }
                avisos += if (referencia == null)
                    "O contrato nao tem adiantamento em aberto: o complemento vence pela condicao de pagamento a partir de hoje."
                else "O ultimo adiantamento em aberto ja venceu: o complemento vence pela condicao de pagamento a partir de hoje."
                return
            }
            val venc = VencimentoTroca(referencia, null, exigeLiberacao = false)
            emitir += novoBoleto(contrato, diferenca, venc)
            previaEmitir += BoletoTroca(null, null, diferenca, referencia.toString(), null)
            return
        }

        val abatimento = diferenca.negate()
        val abertos = classificados
            .filter { it.classe() == ClasseAdiantamento.ABERTO && it.DocStatus == "O" }
            .sortedWith(compareByDescending<AdiantamentoContrato> { data(it.DocDueDate) }.thenBy { it.DocTotal })
        val escolhidos = mutableListOf<AdiantamentoContrato>()
        var acumulado = BigDecimal.ZERO
        for (boleto in abertos) {
            if (acumulado >= abatimento) break
            escolhidos += boleto
            acumulado = acumulado.add(boleto.DocTotal)
        }
        if (acumulado < abatimento) {
            erros += "Valor insuficiente nos adiantamentos em aberto e sem pagamento para abater R$ $abatimento " +
                "(disponivel R$ $acumulado). Adiantamentos pagos ou parcialmente pagos nao sao devolvidos pela troca: " +
                "remova uma quantidade menor, inclua produtos para compensar ou trate o credito com o financeiro."
            return
        }
        val residual = acumulado.subtract(abatimento).setScale(2, RoundingMode.HALF_UP)
        val documentos = adiantamentoService.getByContratoVendaFutura(id).associateBy { it.docEntry }
        escolhidos.forEach { b ->
            val doc = documentos[b.DocEntry]
                ?: throw IllegalStateException("Adiantamento ${b.DocNum} do contrato nao encontrado para devolucao")
            cancelar += doc
            previaCancelar += BoletoTroca(b.DocEntry, b.DocNum, b.DocTotal, data(b.DocDueDate).toString())
        }
        // Read HANA only when the batch emits a replacement that must carry overdue history.
        val originais = if (residual >= CENTAVO) try {
            vencimentosOriginais.consultar(escolhidos.map { it.DocEntry }).also { hana ->
                escolhidos.forEach { b ->
                    val sl = documentos[b.DocEntry] ?: throw IllegalStateException("ODPI ${b.DocEntry} ausente no Service Layer")
                    val row = hana[b.DocEntry] ?: throw IllegalStateException("ODPI ${b.DocEntry} ausente no HANA")
                    val mismatch = row.docEntry != sl.docEntry || row.cardCode != sl.CardCode ||
                        row.docTotal.compareTo(java.math.BigDecimal(sl.DocTotal ?: "0")) != 0 ||
                        row.docDueDate != data(sl.DocDueDate ?: throw IllegalStateException("ODPI ${b.DocEntry} sem DocDueDate no Service Layer")) ||
                        (row.bplId != null && row.bplId.toString() != sl.getBPL_IDAssignedToInvoice())
                    if (mismatch)
                        throw IllegalStateException("ODPI ${b.DocEntry}: Service Layer e HANA apontam para documentos diferentes " +
                            "(DocEntry ${sl.docEntry}/${row.docEntry}, CardCode ${sl.CardCode}/${row.cardCode}, " +
                            "DocTotal ${sl.DocTotal}/${row.docTotal}, DocDueDate ${sl.DocDueDate}/${row.docDueDate}, " +
                            "BPLId ${sl.getBPL_IDAssignedToInvoice()}/${row.bplId})")
                }
            }
        } catch (e: Exception) {
            log.error("Falha ao validar vencimentos originais das ODPIs do contrato {}", id, e)
            erros += e.message?.takeIf { it.contains("apontam para documentos diferentes") }
                ?: "Nao foi possivel confirmar os vencimentos originais no HANA; a troca foi bloqueada por seguranca."
            return
        } else emptyMap()
        if (residual >= CENTAVO) {
            // vencimento em vigor decide se precisa de liberacao/nova data (a troca nunca renova)
            val vigente = escolhidos.minOf { data(it.DocDueDate) }
            // adiantamento ja renegociado (troca anterior com liberacao) guarda o vencimento vencido de verdade:
            // o boleto novo leva o mais antigo, senao a inadimplencia (IFNULL(U_vencimento_original, DueDate))
            // deixaria de ver a divida na segunda troca
            val renegociado = escolhidos.mapNotNull { originais[it.DocEntry]?.original }.minOrNull()
            val decidido = vencimento(vigente, hoje, inadimplencia, regras, erros, avisos, detalhes) ?: run {
                previaEmitir += BoletoTroca(null, null, residual, null, listOfNotNull(renegociado, vigente).min().toString())
                return
            }
            val original = if (renegociado != null) escolhidos.map { b ->
                originais[b.DocEntry]?.original ?: data(b.DocDueDate)
            }.minOrNull() else decidido.original
            val venc = decidido.copy(original = original)
            emitir += novoBoleto(contrato, residual, venc)
            previaEmitir += BoletoTroca(null, null, residual, venc.data.toString(), venc.original?.toString())
        }
    }

    private fun vencimento(original: LocalDate, hoje: LocalDate, inadimplencia: Liberacao?,
                           regras: MutableSet<RegraLiberacaoContrato>, erros: MutableList<String>,
                           avisos: MutableList<String>, detalhes: MutableMap<RegraLiberacaoContrato, String>): VencimentoTroca? {
        val v = VencimentoTroca.decidir(original, hoje, inadimplencia)
        if (v.exigeLiberacao) regras += RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO
        v.erro?.let { erros += it }
        v.aviso?.let { avisos += it }
        if (v.data != null && v.original != null)
            detalhes[RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO] = "novo vencimento ${v.data} (original ${v.original})"
        return v.takeIf { it.data != null }
    }

    private fun novoBoleto(contrato: Contrato, valor: BigDecimal, venc: VencimentoTroca): Document =
        adiantamentoService.adiantamentosVendaFuturaWithoutSave(contrato, PaymentDueDates(valor, venc.data!!)).also {
            it.U_vencimento_original = venc.original?.toString()
        }

    /**
     * Tipo gravado no contrato; contrato anterior ao campo resolve pelo Incoterms do pedido de origem
     * e grava no PUT da troca. Pedido sem Incoterms = INDEFINIDO (a troca recusa).
     */
    internal fun tipoFrete(contrato: Contrato, erros: MutableList<String>): TipoFrete {
        TipoFrete.from(contrato.U_tipoFrete)?.let { return it }
        val tipo = try {
            val pedido = orderService.getById(contrato.U_orderDocEntry).tryGetValue<OrderSales>()
            TipoFrete.doIncoterms(pedido.incotermsEfetivo())
        } catch (e: Exception) {
            erros += "Nao foi possivel ler o pedido de origem ${contrato.U_orderDocEntry} para saber se o contrato e de entrega ou retirada: ${e.message}"
            return TipoFrete.INDEFINIDO
        }
        contrato.U_tipoFrete = tipo.name
        return tipo
    }

    /**
     * O que foi confirmado e o que sera gravado. Valores em dinheiro com tolerancia de R$ 0,01
     * (diferenca e frete novo); o resto do plano pela assinatura. Sem previa = diverge: a gravacao
     * nunca acontece sem o vendedor ter visto o resultado.
     */
    internal fun divergencia(atual: PreviaTroca, esperada: PreviaEsperada?): String? {
        if (esperada == null) return "a confirmacao veio sem a previa"
        if (atual.diferencaTotal.subtract(esperada.diferencaTotal).abs() > CENTAVO)
            return "diferenca de R$ ${esperada.diferencaTotal.setScale(2, RoundingMode.HALF_UP)} para R$ ${atual.diferencaTotal}"
        if (atual.freteNovo.subtract(esperada.freteNovo).abs() > CENTAVO)
            return "frete de R$ ${esperada.freteNovo.setScale(2, RoundingMode.HALF_UP)} para R$ ${atual.freteNovo}"
        if (atual.assinatura != esperada.assinatura)
            return "itens, adiantamentos, vencimentos ou liberacoes da troca"
        return null
    }

    /**
     * Hash do plano: linhas do contrato depois da troca (item, quantidade), tipo e base do frete,
     * adiantamentos devolvidos e emitidos com o valor de cada um (em centavos) e o vencimento (o do
     * devolvido tambem: devolucao de valor exato nao emite residual que denuncie a mudanca), e
     * liberacoes exigidas. A diferenca total e o frete novo ficam fora (comparados com tolerancia de
     * R$ 0,01); avisos e erros tambem (texto, nao plano). Nao e assinado: detecta mudanca entre a
     * previa e a gravacao, nao prova que o vendedor viu a previa.
     */
    internal fun assinatura(contrato: Contrato, previa: PreviaTroca): String {
        fun n(v: Any?): String = when (v) {
            null -> "-"
            is BigDecimal -> v.stripTrailingZeros().toPlainString()
            is Double -> BigDecimal(v.toString()).stripTrailingZeros().toPlainString()
            else -> v.toString()
        }
        val partes = mutableListOf("contrato=${previa.contrato}", "tipo=${previa.tipoFrete}")
        contrato.itens.forEach { partes += "linha=${it.LineId ?: "nova"}|${it.U_itemCode}|${n(it.U_quantity)}" }
        partes += "quantidade=${n(previa.quantidadeNova)}"
        listOf(previa.freteRemovido, previa.freteAdicionado).forEach { partes += "frete=${it?.base ?: "-"}|${n(it?.quantidade)}" }
        // valor de cada documento arredondado a centavos: mesmo total com outro rateio (residual de outro
        // adiantamento, parcelas da condicao) tambem diverge
        previa.boletosCancelar.forEach { partes += "devolve=${it.docEntry}|${centavos(it.valor)}|${it.vencimento ?: "-"}" }
        previa.boletosEmitir.forEach { partes += "emite=${centavos(it.valor)}|${it.vencimento ?: "-"}|${it.vencimentoOriginal ?: "-"}" }
        partes += "liberacoes=${previa.liberacoesNecessarias.joinToString(",")}"
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(partes.joinToString("\n").toByteArray())
        return hash.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun centavos(v: BigDecimal): String = v.setScale(2, RoundingMode.HALF_UP).toPlainString()

    /** So exibicao: falha de cadastro nao derruba a previa (o calculo ja validou o que precisava). */
    private fun localFrete(contrato: Contrato, tabela: FreteTabela?): LocalFrete? = try {
        if (tabela != null)
            LocalFrete(tabela.regiao, tabela.regiaoNome, tabela.localidade,
                freteContratoService.nomeLocalidade(tabela.localidade), usadoNaTabela = true)
        else freteContratoService.localParaExibicao(contrato.U_filial, contrato.U_Localidade)
    } catch (e: Exception) {
        log.warn("Contrato {}: nao foi possivel descrever regiao/localidade do frete: {}", contrato.DocEntry, e.message)
        null
    }

    /**
     * Pedido so com as quantidades validas; cada invalida vira erro. Zero passaria por "lista preenchida"
     * sem trocar nada, negativa inverteria o lado do item (incluir -10 removeria sem conferir o que ja
     * foi entregue), e texto, NaN, infinito ou numero enorme quebrariam o calculo depois da validacao.
     * Frete digitado nao finito ou enorme tambem (negativo segue para a mensagem do FreteTroca).
     */
    private fun quantidadesValidas(pedido: PedidoTroca, erros: MutableList<String>): PedidoTroca {
        fun valida(item: String?, bruta: Any?, quantidade: BigDecimal?): Boolean {
            if (quantidade != null && quantidade.signum() > 0 && quantidade <= MAXIMO_QUANTIDADE) return true
            erros += "A quantidade do produto $item ($bruta) e invalida: informe um numero maior que zero e de no " +
                "maximo ${MAXIMO_QUANTIDADE.toPlainString()}."
            return false
        }
        val saidas = pedido.itemSaida.filter { valida(it.itemCode, it.quantidade, quantidade(it.quantidade)) }
        val entradas = pedido.itemRecebido.filter { valida(it.ItemCode, it.Quantity, quantidade(it.Quantity)) }
        val frete = pedido.freteManualPorUnidade?.takeIf { f ->
            (f.isFinite() && kotlin.math.abs(f) <= MAXIMO_FRETE_UNIDADE.toDouble()).also { ok ->
                if (!ok) erros += "O frete digitado ($f) e invalido: informe um valor por unidade de no maximo " +
                    "R$ ${MAXIMO_FRETE_UNIDADE.toPlainString()}."
            }
        }
        if (saidas.size == pedido.itemSaida.size && entradas.size == pedido.itemRecebido.size && frete == pedido.freteManualPorUnidade)
            return pedido
        return PedidoTroca(pedido.docEntry, saidas, entradas, pedido.liberacoes, frete, pedido.previaEsperada)
    }

    /** Texto do JSON (virgula aceita) ou Double; nulo se nao for numero finito. */
    private fun quantidade(valor: Any?): BigDecimal? = when (valor) {
        is Double -> if (valor.isFinite()) BigDecimal(valor.toString()) else null
        is String -> try { BigDecimal(valor.trim().replace(',', '.')) } catch (e: NumberFormatException) { null }
        else -> null
    }

    /** F8: a troca nao pode tirar do contrato quantidade que ja foi entregue. */
    private fun validaQuantidadeEntregue(contrato: Contrato, pedido: PedidoTroca, entregas: List<Document>, erros: MutableList<String>) {
        val entregue = FreteResidualContrato.entreguePorItem(entregas)
        pedido.itemSaida.groupBy { it.itemCode }.forEach { (item, saidas) ->
            val saida = saidas.fold(BigDecimal.ZERO) { acc, it -> acc.add(BigDecimal(it.quantidade.toString())) }
            val contratado = contrato.itens.filter { it.U_itemCode == item }
                .fold(BigDecimal.ZERO) { acc, it -> acc.add(BigDecimal(it.U_quantity.toString())) }
            val jaEntregue = entregue[item] ?: BigDecimal.ZERO
            val saldo = contratado.subtract(jaEntregue)
            if (saida > saldo.add(BigDecimal("0.0001")))
                erros += "Nao e possivel retirar ${saida.stripTrailingZeros().toPlainString()} de $item: ja foram entregues " +
                    "${jaEntregue.stripTrailingZeros().toPlainString()} de ${contratado.stripTrailingZeros().toPlainString()} " +
                    "contratados (saldo ${saldo.max(BigDecimal.ZERO).stripTrailingZeros().toPlainString()})."
        }
    }

    /**
     * Notas de entrega (U_entrega_vf = 1) e devolucoes do contrato: a mesma base que a
     * SBO_SP_VALIDACAO_VENDA_FUTURA usa para o rateio do frete.
     */
    private fun entregasFaturadas(idContrato: Int): List<Document> {
        val filter = Filter(
            Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL),
            Predicate("U_venda_futura", idContrato, Condicao.EQUAL))
        return invoiceService.getAll(Document::class.java, filter).filter { it.U_entrega_vf == 1 } +
            creditNotesService.getAll(Document::class.java, filter)
    }

    /**
     * Localidade de entrega para o frete da quantidade adicionada. Contrato com frete e sem
     * localidade (o schedule engole a falha ao resolver o destino) resolve pelo endereco do pedido
     * original; vai gravado no PUT da troca.
     */
    fun garanteLocalidade(contrato: Contrato): Int {
        contrato.U_Localidade?.let { return it }
        try {
            val pedido = orderService.getById(contrato.U_orderDocEntry).tryGetValue<OrderSales>()
            val localidade = freteContratoService.localidadeDoEndereco(contrato.U_cardCode, pedido.shipToCode, AddresType.bo_ShipTo)
            contrato.U_RegiaoCode = freteContratoService.regiaoVigente(contrato.U_filial).Code
            contrato.U_Localidade = localidade
            return localidade
        } catch (e: Exception) {
            throw Exception("O contrato ${contrato.DocEntry} nao possui localidade de entrega e nao foi " +
                "possivel resolve-la pelo pedido ${contrato.U_orderDocEntry}: ${e.message}")
        }
    }

    private fun capturar(erros: MutableList<String>, bloco: () -> Unit) {
        try {
            bloco()
        } catch (e: Exception) {
            erros += e.message ?: e.toString()
        }
    }

    /** As SQLQueries do Service Layer as vezes devolvem a data sem separadores (yyyyMMdd). */
    internal fun data(valor: String): LocalDate {
        val v = valor.trim()
        return if (v.length >= 8 && v.take(8).all { it.isDigit() })
            LocalDate.parse(v.take(8), DateTimeFormatter.BASIC_ISO_DATE)
        else LocalDate.parse(v.take(10))
    }

    companion object {
        private val CENTAVO = BigDecimal("0.01")
        private val MAXIMO_QUANTIDADE = BigDecimal("10000000")
        private val MAXIMO_FRETE_UNIDADE = BigDecimal("1000000")
    }
}
