package br.andrew.sap.services.comercial.troca

import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.abstracts.nadaEnviado
import br.andrew.sap.services.abstracts.sapSemResposta
import br.andrew.sap.services.comercial.emReaisPorUnidade
import br.andrew.sap.model.self.vendafutura.descricao
import br.andrew.sap.services.comercial.emReais
import br.andrew.sap.infrastructure.sha256Hex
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
import br.andrew.sap.services.comercial.RESIDUO_ABSORVIDO
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.rastreio.HistoricoContratoService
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
    /** Condicao (OCTG.GroupNum) que precifica os produtos novos; no contrato antigo, a do pedido original. */
    val condicaoPagamento: Int? = null,
) {
    val podeConfirmar: Boolean get() = erros.isEmpty() && liberacoesFaltantes.isEmpty()
}

/** A troca recalculada na gravacao nao bate com a previa que o vendedor confirmou. */
class ResultadoTrocaIncertoException(cause: Throwable) : RuntimeException(cause)

class PreviaDivergenteException(val motivo: String, val previa: PreviaTroca) : RuntimeException(
    "Os valores da troca mudaram desde a prévia ($motivo). Revise a prévia e confirme de novo.")

/** Resposta do POST da troca. */
data class ResultadoTroca(val respostas: List<BatchResponse>, val avisos: List<String>) {
    companion object {
        /** A troca cria o adiantamento, mas nao gera o boleto dele: sem o aviso o cliente fica sem cobranca. */
        fun de(respostas: List<BatchResponse>) = ResultadoTroca(respostas, HistoricoContratoService.documentosGerados(respostas)
            .filter { it.DocObjectCode == "oDownPayments" }
            .map {
                val identificador = it.DocNum?.toString() ?: "com DocEntry ${it.DocEntry}"
                "O adiantamento $identificador foi criado sem boleto. Gere o boleto pela cobrança."
            })
    }
}

class PlanoTroca(
    val contrato: Contrato,
    val previa: PreviaTroca,
    val regras: Set<RegraLiberacaoContrato>,
    val batch: BatchList?,
    val detalhes: Map<RegraLiberacaoContrato, String>,
    /** Item em mais de uma linha antes da troca: a posicao de cada uma, como a tela mostra (1, 2... na ordem do LineId). */
    val linhasRepetidas: Map<Pair<String, Int?>, Int>,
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
    private val reservasRetirada: ReservasRetiradaVendaFutura,
) {
    private val log = LoggerFactory.getLogger(TrocaContratoService::class.java)
    // "Hoje" no fuso do negocio (como a liberacao): num container em UTC, depois das 20h em Porto Velho o
    // adiantamento que vence hoje contava como vencido.
    internal var clock: Clock = Clock.system(java.time.ZoneId.of("America/Porto_Velho"))

    @org.springframework.beans.factory.annotation.Value("\${venda-futura.zona-negocio:America/Porto_Velho}")
    fun definirZonaNegocio(zona: String) { clock = Clock.system(java.time.ZoneId.of(zona)) }

    /** Historico do contrato (@AR_CF_EVENTO): uma chamada, so depois do batch confirmado pelo SAP. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: br.andrew.sap.services.rastreio.HistoricoContratoService? = null

    fun previa(pedido: PedidoTroca, solicitante: Solicitante): PreviaTroca = planejar(pedido, solicitante).previa

    fun executar(pedido: PedidoTroca, solicitante: Solicitante): List<BatchResponse> {
        val id = pedido.docEntry.trim().toIntOrNull() ?: throw IllegalArgumentException("Contrato inválido: ${pedido.docEntry}")
        var enviado = false
        return try { trava.executar(id) { verificar ->
            bloqueioDecisao?.exigirLiberado(id)
            val plano = planejar(pedido, solicitante)
            if (plano.previa.erros.isNotEmpty())
                throw IllegalStateException(plano.previa.erros.joinToString(" "))
            if (plano.previa.liberacoesFaltantes.isNotEmpty())
                throw LiberacaoNecessariaException(plano.previa.liberacoesFaltantes.map { RegraLiberacaoContrato.exigir(it) }.toSet())
            // antes de reservar as liberacoes: recusada aqui, nenhum nonce fica preso
            divergencia(plano.previa, pedido.previaEsperada)?.let { throw PreviaDivergenteException(it, plano.previa) }
            conferirPagamentoNoBanco(plano.contrato, plano.previa.boletosCancelar)
            val batch = plano.batch ?: throw IllegalStateException("Troca sem gravação montada")
            try {
                liberacaoService.executar(id, solicitante, pedido.liberacoes, plano.regras, detalhes = { plano.detalhes }) { _ ->
                    verificar()
                    log.info("Enviando ao sap a troca do contrato {} (frete {} -> {}, diferenca {})",
                        id, plano.previa.freteAtual, plano.previa.freteNovo, plano.previa.diferencaTotal)
                    enviado = true
                    try {
                        val gravada = try { batchService.run(batch) } catch (e: Exception) {
                            if (!nadaEnviado(e)) throw e
                            enviado = false
                            throw SapIndisponivelException(e)
                        }
                        gravada.also { historico?.registrarTroca(plano.previa, pedido, it, plano.linhasRepetidas) }
                    } catch (e: Exception) {
                        if (e is br.andrew.sap.services.batch.BatchRecusadoException) throw e
                        if (e is SapIndisponivelException) throw e
                        throw ResultadoTrocaIncertoException(e)
                    }
                }
            } catch (e: Exception) {
                if (e is ResultadoTrocaIncertoException) throw e
                if (enviado && e !is br.andrew.sap.services.batch.BatchRecusadoException)
                    throw ResultadoTrocaIncertoException(e)
                throw e
            }
        } } catch (e: org.springframework.web.client.RestClientException) {
            // leitura sem resposta antes do envio: a troca nem saiu
            throw if (!enviado && sapSemResposta(e)) SapIndisponivelException(e) else e
        }
    }

    /** Nulo so nos testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired
    var saldoContrato: br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService? = null

    /** Contrato a espera de decisao que nao pode ser trocado. Nulo so nos testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired
    var bloqueioDecisao: br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato? = null

    /** Boletos no BankPlus e PIX do adiantamento. Opcionais so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var boletosBanco: br.andrew.sap.services.comercial.StatusBoletoAdiantamentoService? = null
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var pixAdiantamento: br.andrew.sap.services.comercial.ConferenciaPixAdiantamento? = null

    /**
     * A troca devolve ODPIs que o SAP ainda ve sem pagamento. O cliente pode ter pago o boleto ou o PIX e o SAP
     * nao ter baixado: devolver a ODPI deixaria o pagamento sem destino. So na gravacao (a previa nao consulta o
     * banco) e falhando fechado: banco fora do ar = troca recusada, tente novamente.
     * Como no "Devolver adiantamento", todo boleto precisa estar cancelado no banco (decisao do usuario de
     * 2026-12-21): um boleto ativo continua pagavel depois que a ODPI dele foi devolvida.
     */
    internal fun conferirPagamentoNoBanco(contrato: Contrato, devolver: List<BoletoTroca>) {
        devolver.mapNotNull { it.docEntry }.forEach { docEntry ->
            val numero = devolver.first { it.docEntry == docEntry }.docNum ?: docEntry
            val banco = checkNotNull(boletosBanco) { "Consulta de boletos no banco indisponível; troca não gravada" }
            val status = try { banco.consultar(docEntry, contrato.U_filial) } catch (e: Exception) {
                throw IllegalStateException("Não foi possível conferir no banco o boleto do adiantamento Nº $numero, " +
                    "que a troca devolveria; tente novamente", e)
            }
            val ativos = status.filter { it.status?.trim()?.equals("Cancelado", true) != true }
            if (ativos.isNotEmpty())
                throw IllegalStateException("O boleto do adiantamento Nº $numero não está cancelado no banco " +
                    "(${ativos.joinToString { "${it.status ?: "status desconhecido"}, nosso número ${it.nossoNumero ?: "-"}" }}). " +
                    "Peça o cancelamento na cobrança e tente novamente.")
            pixAdiantamento?.conferir(adiantamentoService.getById(docEntry).tryGetValue<br.andrew.sap.model.sap.documents.DownPayment>())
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
        bloqueioDecisao?.motivo(id)?.let { erros += "$it." }

        // Com saldo a entregar o contrato na pratica esta aberto: o PUT da troca ja grava o status junto.
        if (saldoContrato?.deveReabrir(contrato) == true) {
            avisos += "O contrato estava ${contrato.U_status.descricao()} e tem saldo a entregar: volta para aberto com a troca."
            contrato.U_status = Status.aberto
        }
        if (contrato.U_status != Status.aberto)
            erros += if (saldoContrato?.paradoPorDecisao(contrato) == true)
                "A situação deste contrato (${contrato.U_status.descricao()}) foi mantida por decisão, e a troca não está disponível para ele."
            else "Só contrato aberto pode ser trocado (situação atual: ${contrato.U_status.descricao()})."
        if (pedidoRecebido.itemSaida.isEmpty() && pedidoRecebido.itemRecebido.isEmpty())
            erros += "Informe os itens que saem e/ou entram na troca."
        erros += errosQuantidade
        // Read the pending quote before the order: conversion creates the order before closing the quote.
        if (reservasRetirada.existem(id))
            erros += "Existe cotação ou autorização de retirada pendente para este contrato; resolva antes da troca."
        if (orderService.getByContrato(contrato).size > 0)
            erros += "Existem entregas programadas para este contrato; cancele-as antes de fazer a troca."

        val tipo = tipoFrete(contrato, erros)
        val entregas = entregasFaturadas(id)
        val saldo = FreteResidualContrato.saldo(contrato.U_valorFrete, contrato.quantidadeTotal(), entregas)
        validaQuantidadeEntregue(id, contrato, pedido, erros)

        val temCondicao = garanteCondicaoPagamento(contrato, exigida = pedido.itemRecebido.isNotEmpty(), erros)
        if (pedido.itemRecebido.isNotEmpty() && temCondicao)
            capturar(erros) { condicaoPagamentoContratoService.validaPrecosDaTroca(contrato, pedido) }

        val quantidadeAtual = BigDecimal(contrato.quantidadeTotal().toString())
        val produtosAtual = contrato.totalProdutos().setScale(2, RoundingMode.HALF_UP)
        val freteAtual = BigDecimal(contrato.U_valorFrete.toString()).setScale(2, RoundingMode.HALF_UP)
        val totalAtual = contrato.total()
        val adicionada = pedido.itemRecebido.fold(BigDecimal.ZERO) { acc, it -> acc.add(quantidade(it.Quantity)!!) }
        val removida = pedido.itemSaida.fold(BigDecimal.ZERO) { acc, it -> acc.add(BigDecimal(it.quantidade.toString())) }

        val descontos = descontoTroca.verificar(contrato, pedido)
        if (descontos.acimaDoLimite.isNotEmpty()) regras += RegraLiberacaoContrato.DESCONTO_CONTRATO

        val linhasRepetidas = contrato.itens.groupBy { it.U_itemCode }.filterValues { it.size > 1 }.flatMap { (item, linhas) ->
            linhas.sortedBy { it.LineId }.mapIndexed { i, linha -> (item to linha.LineId) to i + 1 }
        }.toMap()
        capturar(erros) { contrato.troca(pedido, itemService, comissaoService) }
        // contrato sem linha nao e reducao, e cancelamento: e o PUT omitiria a colecao vazia
        // (@JsonInclude NON_EMPTY), deixando no SAP os itens antigos com o frete e os adiantamentos novos
        if (contrato.itens.isEmpty() && pedido.itemSaida.isNotEmpty())
            erros += "Não é possível remover todos os produtos do contrato pela troca. Para desistir do contrato inteiro, " +
                "use \"Cancelar Contrato\"."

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
                "frete digitado ${it.porUnidade.emReaisPorUnidade()}/un x ${it.quantidade} = ${it.total.emReais()}" }
        }

        if (contratoService.temTituloVencidoNoContrato(contrato.U_cardCode, id)) {
            regras += RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO
            avisos += "O contrato tem adiantamento vencido: a troca precisa de liberação de inadimplência."
        }

        val disponiveis = try {
            liberacaoService.disponiveis(id, solicitante.chave, pedido.liberacoes)
        } catch (e: LiberacaoIndisponivelException) {
            if (!pedido.liberacoes.isNullOrEmpty()) avisos += e.message ?: "Liberação indisponível"
            emptyMap()
        }

        // frete digitado: so vale o valor que o liberador aprovou no codigo
        if (frete.exigeLiberacaoFrete) disponiveis[RegraLiberacaoContrato.FRETE_TROCA]?.let { lib ->
            val digitado = pedido.freteManualPorUnidade?.let { BigDecimal(it.toString()) }
            val aprovado = lib.frete
            if (aprovado == null)
                erros += "A liberação de frete não tem o valor aprovado: peça ao liberador um novo código com o frete por unidade."
            else if (digitado == null || digitado.compareTo(aprovado) != 0)
                erros += "O frete digitado (${digitado?.emReaisPorUnidade() ?: "não informado"}/un) difere do aprovado na liberação (${aprovado.emReaisPorUnidade()}/un)."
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
        if (erros.isEmpty()) {
            val inadimplencia = disponiveis[RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO]
            planejaBoletos(contrato, diferencaTotal, inadimplencia,
                regras, erros, avisos, detalhes, cancelar, emitir, previaCancelar, previaEmitir)
            if (erros.isEmpty() && previaEmitir.isEmpty()) VencimentoTroca.digitado(inadimplencia)?.let {
                avisos += "A troca não gera adiantamento novo: o vencimento ${VencimentoTroca.br(it)}, digitado na liberação, não é usado."
            }
        }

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
            condicaoPagamento = contrato.U_condicaoPagamento,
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
        return PlanoTroca(contrato, previa, regras, batch, detalhes, linhasRepetidas)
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
     * Com data digitada na liberacao, ela vence as duas regras: o complemento sai num adiantamento so, com essa data.
     * Diferenca negativa: devolve boletos em aberto SEM pagamento (classe ABERTO) ate cobrir o
     * abatimento e emite o residual, com o U_vencimento_original mais antigo dos devolvidos (renegociacao
     * anterior) ou o vencimento deles quando a troca precisa de nova data. Boleto pago ou parcialmente pago nunca e devolvido pela troca.
     * Contrato sem boleto valido nao gera nem devolve nada: o saldo sai em "Emitir boletos".
     * Complemento ou residual de ate [RESIDUO_ABSORVIDO] nao vira adiantamento, como na emissao: fica no saldo do contrato.
     * Abatimento de ate esse valor nao devolve nem reemite nada: fica como credito do cliente no adiantamento, sem lancamento.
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
                "O contrato ainda não tem adiantamento válido: a diferença de ${diferenca.emReais()} fica para \"Gerar adiantamentos\"."
            else "O contrato ainda não tem adiantamento válido: nada a devolver, \"Gerar adiantamentos\" já usa o novo total."
            return
        }
        val errosAntes = erros.size
        ajustaAdiantamentos(contrato, classificados, diferenca, inadimplencia, regras, erros, avisos, detalhes, cancelar, emitir,
            previaCancelar, previaEmitir)
        if (erros.size == errosAntes) avisoAcumulado(contrato, classificados, previaCancelar, previaEmitir)?.let { avisos += it }
    }

    /**
     * O limite de [RESIDUO_ABSORVIDO] olha so a diferenca desta troca, e os centavos de varias trocas se somam. So informa: devolver
     * ou recusar por causa do acumulado traria de volta a devolucao por centavos. Mesma conta do saldo de "Gerar adiantamentos".
     */
    private fun avisoAcumulado(contrato: Contrato, classificados: List<AdiantamentoContrato>, cancelar: List<BoletoTroca>,
                               emitir: List<BoletoTroca>): String? {
        val adiantado = classificados.sumOf { it.valorConsiderado() } - cancelar.sumOf { it.valor } + emitir.sumOf { it.valor }
        val falta = contrato.total().subtract(adiantado).setScale(2, RoundingMode.HALF_UP)
        return when {
            falta > RESIDUO_ABSORVIDO -> "Depois da troca, os adiantamentos do contrato somam ${falta.emReais()} a menos que o total dele: " +
                "use \"Gerar adiantamentos\" para emitir a diferença acumulada."
            falta.negate() > RESIDUO_ABSORVIDO -> {
                val cancelados = cancelar.mapNotNull { it.docEntry }.toSet()
                val aberto = aCobrar(classificados.filter { it.DocEntry !in cancelados }) + emitir.sumOf { it.valor }
                "Depois da troca, os adiantamentos do contrato somam ${falta.negate().emReais()} a mais que o total dele, somando as " +
                    "diferenças anteriores: ${destinoDaSobra(falta.negate(), aberto)}."
            }
            else -> null
        }
    }

    /** O que o cliente ainda deve nos adiantamentos validos. */
    private fun aCobrar(adiantamentos: List<AdiantamentoContrato>): BigDecimal = adiantamentos
        .filter { it.DocStatus == "O" && it.classe() !in setOf(ClasseAdiantamento.CANCELADO, ClasseAdiantamento.DEVOLVIDO, ClasseAdiantamento.PAGO) }
        .sumOf { (it.DocTotal - it.Pago).max(BigDecimal.ZERO) }

    /** So e credito o que o cliente ja pagou: enquanto ha adiantamento em aberto, a sobra ainda esta sendo cobrada dele. */
    private fun destinoDaSobra(sobra: BigDecimal, aberto: BigDecimal): String = when {
        aberto.signum() <= 0 -> "o valor é crédito do cliente e permanece no adiantamento"
        aberto >= sobra -> "o valor ainda está sendo cobrado do cliente no adiantamento em aberto"
        else -> "${aberto.emReais()} ainda estão sendo cobrados do cliente no adiantamento em aberto, e o restante é crédito dele"
    }

    private fun ajustaAdiantamentos(contrato: Contrato, classificados: List<AdiantamentoContrato>, diferenca: BigDecimal,
                                    inadimplencia: Liberacao?, regras: MutableSet<RegraLiberacaoContrato>, erros: MutableList<String>,
                                    avisos: MutableList<String>, detalhes: MutableMap<RegraLiberacaoContrato, String>,
                                    cancelar: MutableList<Document>, emitir: MutableList<Document>,
                                    previaCancelar: MutableList<BoletoTroca>, previaEmitir: MutableList<BoletoTroca>) {
        val id = contrato.DocEntry!!
        val hoje = LocalDate.now(clock)

        if (diferenca.signum() > 0) {
            if (diferenca <= RESIDUO_ABSORVIDO) {
                avisos += avisoAbsorvido(diferenca)
                return
            }
            VencimentoTroca.digitado(inadimplencia)?.let { digitado ->
                // a data usada consome a liberacao, mesmo que o titulo vencido tenha sido pago nesse meio tempo
                regras += RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO
                detalhes[RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO] = "novo vencimento $digitado (complemento da troca)"
                avisos += "O complemento sai em um só adiantamento, com vencimento em ${VencimentoTroca.br(digitado)}, a data digitada na " +
                    "liberação de inadimplência. Ela vale no lugar do vencimento dos adiantamentos em aberto e da condição de pagamento."
                emitir += novoBoleto(contrato, diferenca, VencimentoTroca(digitado, null, exigeLiberacao = true))
                previaEmitir += BoletoTroca(null, null, diferenca, digitado.toString(), null)
                return
            }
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
                    semParcelaAbsorvida(adiantamentoService.vencimentosPelaCondicao(contrato, diferenca, hoje)).forEach { parcela ->
                        val venc = VencimentoTroca(VencimentoTroca.comPrazoMinimo(parcela.dueDate, hoje), null, exigeLiberacao = false)
                        emitir += novoBoleto(contrato, parcela.value, venc)
                        previaEmitir += BoletoTroca(null, null, parcela.value, venc.data.toString(), null)
                    }
                }
                avisos += if (referencia == null)
                    "O contrato não tem adiantamento em aberto: o complemento vence pela condição de pagamento a partir de hoje."
                else "O último adiantamento em aberto já venceu: o complemento vence pela condição de pagamento a partir de hoje."
                return
            }
            val venc = VencimentoTroca(VencimentoTroca.comPrazoMinimo(referencia, hoje), null, exigeLiberacao = false)
            emitir += novoBoleto(contrato, diferenca, venc)
            previaEmitir += BoletoTroca(null, null, diferenca, venc.data.toString(), null)
            return
        }

        val abatimento = diferenca.negate()
        if (abatimento <= RESIDUO_ABSORVIDO) {
            avisos += "O contrato fica ${abatimento.emReais()} menor (até ${RESIDUO_ABSORVIDO.emReais()}): " +
                "${destinoDaSobra(abatimento, aCobrar(classificados))}. Não há devolução nem novo adiantamento."
            return
        }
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
            erros += "Valor insuficiente nos adiantamentos em aberto e sem pagamento para abater ${abatimento.emReais()} " +
                "(disponível ${acumulado.emReais()}). Adiantamentos pagos ou parcialmente pagos não são devolvidos pela troca: " +
                "remova uma quantidade menor, inclua produtos para compensar ou trate o crédito com o financeiro."
            return
        }
        val residual = acumulado.subtract(abatimento).setScale(2, RoundingMode.HALF_UP)
        val documentos = adiantamentoService.getByContratoVendaFutura(id).associateBy { it.docEntry }
        escolhidos.forEach { b ->
            val doc = documentos[b.DocEntry]
                ?: throw IllegalStateException("Adiantamento ${b.DocNum} do contrato não encontrado para devolução")
            cancelar += doc
            previaCancelar += BoletoTroca(b.DocEntry, b.DocNum, b.DocTotal, data(b.DocDueDate).toString())
        }
        avisos += classificacaoAdiantamentos.avisosDoPix(id, escolhidos.map { it.DocEntry })
        // Read HANA only when the batch emits a replacement that must carry overdue history.
        val originais = if (residual > RESIDUO_ABSORVIDO) try {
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
                ?: "Não foi possível confirmar os vencimentos originais no HANA; a troca foi bloqueada por segurança."
            return
        } else emptyMap()
        if (residual.signum() > 0 && residual <= RESIDUO_ABSORVIDO) avisos += avisoAbsorvido(residual)
        if (residual > RESIDUO_ABSORVIDO) {
            // vencimento em vigor decide se precisa de liberacao/nova data (so a liberacao renova)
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

    private fun avisoAbsorvido(valor: BigDecimal) =
        "O valor de ${valor.emReais()} é absorvido (até ${RESIDUO_ABSORVIDO.emReais()}): fica no saldo do contrato, sem adiantamento a emitir."

    /** Parcela de ate [RESIDUO_ABSORVIDO] passa para a proxima; a que sobra no fim soma na ultima. O total nao muda. */
    private fun semParcelaAbsorvida(parcelas: List<PaymentDueDates>): List<PaymentDueDates> {
        val juntas = mutableListOf<PaymentDueDates>()
        var transporte = BigDecimal.ZERO
        for (parcela in parcelas) {
            transporte += parcela.value
            if (transporte > RESIDUO_ABSORVIDO) {
                juntas += PaymentDueDates(transporte, parcela.dueDate)
                transporte = BigDecimal.ZERO
            }
        }
        val ultima = juntas.lastOrNull() ?: return parcelas
        return juntas.dropLast(1) + PaymentDueDates(ultima.value + transporte, ultima.dueDate)
    }

    private fun vencimento(original: LocalDate, hoje: LocalDate, inadimplencia: Liberacao?,
                           regras: MutableSet<RegraLiberacaoContrato>, erros: MutableList<String>,
                           avisos: MutableList<String>, detalhes: MutableMap<RegraLiberacaoContrato, String>): VencimentoTroca? {
        val v = VencimentoTroca.decidir(original, hoje, inadimplencia)
        if (v.exigeLiberacao) regras += RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO
        v.erro?.let { erros += it }
        v.aviso?.let { avisos += it }
        if (v.data != null && v.exigeLiberacao)
            detalhes[RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO] = "novo vencimento ${v.data} (original $original)"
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
            erros += "Não foi possível ler o pedido de origem ${contrato.U_orderDocEntry} para saber se o contrato é de entrega ou retirada: ${e.message}"
            return TipoFrete.INDEFINIDO
        }
        contrato.U_tipoFrete = tipo.name
        return tipo
    }

    private fun sentido(diferenca: BigDecimal) = when (diferenca.signum()) {
        1 -> "${diferenca.emReais()} a pagar"
        -1 -> "${diferenca.negate().emReais()} a devolver"
        else -> "sem diferença"
    }

    /**
     * O que foi confirmado e o que sera gravado. Valores em dinheiro com tolerancia de R$ 0,01
     * (diferenca e frete novo); o resto do plano pela assinatura. Sem previa = diverge: a gravacao
     * nunca acontece sem o vendedor ter visto o resultado.
     */
    internal fun divergencia(atual: PreviaTroca, esperada: PreviaEsperada?): String? {
        if (esperada == null) return "a confirmação veio sem a prévia"
        if (atual.diferencaTotal.subtract(esperada.diferencaTotal).abs() > CENTAVO)
            return "antes ${sentido(esperada.diferencaTotal)}, agora ${sentido(atual.diferencaTotal)}"
        if (atual.freteNovo.subtract(esperada.freteNovo).abs() > CENTAVO)
            return "frete de ${esperada.freteNovo.emReais()} para ${atual.freteNovo.emReais()}"
        if (atual.assinatura != esperada.assinatura)
            return "itens, adiantamentos, vencimentos ou liberações da troca"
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
        return sha256Hex(partes.joinToString("\n")).take(32)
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
            erros += "A quantidade do produto $item ($bruta) é inválida: informe um número maior que zero e de no " +
                "máximo ${MAXIMO_QUANTIDADE.toPlainString()}."
            return false
        }
        val saidas = pedido.itemSaida.filter { valida(it.itemCode, it.quantidade, quantidade(it.quantidade)) }
        val entradas = pedido.itemRecebido.filter { valida(it.ItemCode, it.Quantity, quantidade(it.Quantity)) }
        val frete = pedido.freteManualPorUnidade?.takeIf { f ->
            (f.isFinite() && kotlin.math.abs(f) <= MAXIMO_FRETE_UNIDADE.toDouble()).also { ok ->
                if (!ok) erros += "O frete digitado ($f) é inválido: informe um valor por unidade de no máximo " +
                    "${MAXIMO_FRETE_UNIDADE.emReais()}."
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

    /**
     * F8: a troca nao pode tirar do contrato quantidade que ja foi entregue. Pelo saldo da retirada e da tela, que nao conta duas
     * vezes a devolucao lancada em dobro (contrato 159). O reservado nao entra: retirada pendente ja impede a troca inteira.
     * O frete residual continua com todas as devolucoes, porque precisa fechar com a SBO_SP_VALIDACAO_VENDA_FUTURA.
     */
    private fun validaQuantidadeEntregue(id: Int, contrato: Contrato, pedido: PedidoTroca, erros: MutableList<String>) {
        if (pedido.itemSaida.isEmpty()) return
        val saldos = checkNotNull(saldoContrato) { "Saldo do contrato indisponível; troca não conferida" }.itens(id).associateBy { it.item }
        pedido.itemSaida.groupBy { it.itemCode }.forEach { (item, saidas) ->
            val saida = saidas.fold(BigDecimal.ZERO) { acc, it -> acc.add(BigDecimal(it.quantidade.toString())) }
            val contratado = contrato.itens.filter { it.U_itemCode == item }
                .fold(BigDecimal.ZERO) { acc, it -> acc.add(BigDecimal(it.U_quantity.toString())) }
            // item que nao e do contrato sai pela mensagem abaixo; o do contrato sem saldo lido nao pode passar como nada entregue
            val jaEntregue = saldos[item]?.entregue ?: if (contratado.signum() == 0) BigDecimal.ZERO
                else throw IllegalStateException("Não foi possível conferir o saldo de $item no contrato")
            val saldo = contratado.subtract(jaEntregue)
            if (saida > saldo.add(BigDecimal("0.0001")))
                erros += "Não é possível retirar ${saida.stripTrailingZeros().toPlainString()} de $item: já foram entregues " +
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
            throw Exception("O contrato ${contrato.DocEntry} não possui localidade de entrega e não foi " +
                "possível resolvê-la pelo pedido ${contrato.U_orderDocEntry}: ${e.message}")
        }
    }

    /**
     * Contrato criado antes de guardar a condicao de pagamento: usa a do pedido original, que vai gravada no PUT da troca,
     * sob a trava e junto com ela. A previa so mostra. Sem condicao, so impede a troca com produto novo, que depende dela.
     */
    private fun garanteCondicaoPagamento(contrato: Contrato, exigida: Boolean, erros: MutableList<String>): Boolean {
        if (contrato.U_condicaoPagamento != null) return true
        try {
            contrato.U_condicaoPagamento = condicaoPagamentoContratoService.condicaoDoPedido(contrato)
        } catch (e: Exception) {
            log.warn("Contrato {}: condicao de pagamento do pedido original nao encontrada", contrato.DocEntry, e)
            if (exigida) erros += e.message ?: e.toString()
        }
        return contrato.U_condicaoPagamento != null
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
