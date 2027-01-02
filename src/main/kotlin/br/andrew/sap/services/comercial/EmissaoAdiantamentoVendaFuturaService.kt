package br.andrew.sap.services.comercial

import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.comercial.operacao.AndamentoOperacao
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class AdiantamentoEmissaoResumo(
    val docEntry: Int,
    val docNum: Int,
    val vencimento: String,
    val valor: BigDecimal,
    val classe: ClasseAdiantamento,
    val valorConsiderado: BigDecimal,
)

data class PreviaEmissaoAdiantamento(
    val total: BigDecimal,
    val saldo: BigDecimal,
    val adiantamentos: List<AdiantamentoEmissaoResumo>,
    val avisos: List<String> = emptyList(),
    val bloqueio: String? = null,
    /** O que a emissao vai criar agora, na mesma conta dela ([EmissaoAdiantamentoVendaFuturaService.emitir]). Vazia so com [bloqueio]. */
    val parcelas: List<ParcelaEmissao> = emptyList(),
    /** Emissao anterior interrompida: [parcelas] sao so as que faltaram, nas datas combinadas. */
    val retomada: Boolean = false,
)

fun previaEmissao(total: BigDecimal, adiantamentos: List<AdiantamentoContrato>): PreviaEmissaoAdiantamento {
    val linhas = adiantamentos.map {
        AdiantamentoEmissaoResumo(it.DocEntry, it.DocNum, it.vencimento().toString(), it.DocTotal, it.classe(), it.valorConsiderado())
    }
    return PreviaEmissaoAdiantamento(total, total - linhas.sumOf { it.valorConsiderado }, linhas)
}

data class ParcelaEmissao(val parcela: Int, val vencimento: String, val valor: BigDecimal)

data class ResultadoEmissaoAdiantamento(val avisos: List<String>, val documentos: List<DocumentoGerado> = listOf())

/** Saldo de ate este valor e absorvido, sem adiantamento nem boleto (decisao do usuario de 2026-12-21; mesma folga do vinculo). */
internal val RESIDUO_ABSORVIDO = BigDecimal("0.10")

private val PRAZO_BOLETOS = Duration.ofMillis(800)
private const val CONSULTAS_SIMULTANEAS = 4

/**
 * Titulo novo com data calculada pelo sistema vence no minimo amanha. Nao passam por aqui a data digitada numa liberacao nem a
 * equalizacao, que mantem o vencimento original mesmo vencido (decisao do usuario de 2026-12-30).
 */
internal fun vencimentoNovo(data: LocalDate, hoje: LocalDate): LocalDate = maxOf(data, hoje.plusDays(1))

/**
 * Due date of the balance: the last valid advance's, unless it is already past. Then the contract
 * payment terms apply from today (same rule as the troca): a balance must not be born overdue.
 */
fun vencimentoSaldo(ultimoValido: LocalDate?, hoje: LocalDate = CarimboPortal.hoje()): LocalDate? =
    ultimoValido?.takeIf { !it.isBefore(hoje) }?.let { vencimentoNovo(it, hoje) }

@Service
class EmissaoAdiantamentoVendaFuturaService(
    private val contratos: ContratoVendaFuturaService,
    private val classificacao: AdiantamentoContratoService,
    private val adiantamentos: DownPaymentService,
    private val trava: TravaContratoVendaFutura,
) {
    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    /** Boletos no BankPlus. Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var boletos: StatusBoletoAdiantamentoService? = null

    /**
     * Com registro automático, adiantamentos em aberto sem boleto podem indicar uma emissão anterior interrompida
     * depois de gravar a ODPI e antes do BankPlus. O saldo ja os conta, entao a nova emissao nao os
     * refaz; avisa para gerar o boleto pela cobranca (gerar aqui arriscaria boleto em dobro).
     */
    internal fun semBoleto(lista: List<AdiantamentoContrato>, filial: Int): List<String> {
        if (!adiantamentos.boletoAutomatico) return emptyList()
        val consulta = boletos ?: return emptyList()
        return lista.filter { it.classe() == ClasseAdiantamento.ABERTO }.mapNotNull { avisoBoleto(consulta, it, filial) }
    }

    private fun avisoBoleto(consulta: StatusBoletoAdiantamentoService, adiantamento: AdiantamentoContrato, filial: Int): String? = try {
        if (consulta.consultar(adiantamento.DocEntry, filial).any { !it.nossoNumero.isNullOrBlank() }) null
        else "Adiantamento Nº ${adiantamento.DocNum} (DocEntry ${adiantamento.DocEntry}) está sem boleto no BankPlus. " +
            "Gere o boleto pela cobrança."
    } catch (e: Exception) {
        naoConferido(adiantamento)
    }

    private fun naoConferido(adiantamento: AdiantamentoContrato) =
        "Não foi possível conferir o boleto do adiantamento Nº ${adiantamento.DocNum} no BankPlus."

    /**
     * [semBoleto] para a previa, com prazo para a lista toda: o proxy corta a resposta em cerca de 1,6 s e sem a previa nao
     * ha emissao. O que nao respondeu no prazo vira aviso; a emissao, que roda fora da requisicao, confere tudo sem prazo.
     */
    internal fun semBoletoNoPrazo(lista: List<AdiantamentoContrato>, filial: Int, prazo: Duration = PRAZO_BOLETOS): List<String> {
        if (!adiantamentos.boletoAutomatico) return emptyList()
        val consulta = boletos ?: return emptyList()
        val abertos = lista.filter { it.classe() == ClasseAdiantamento.ABERTO }
        if (abertos.isEmpty()) return emptyList()
        val executor = Executors.newFixedThreadPool(minOf(abertos.size, CONSULTAS_SIMULTANEAS), Thread.ofVirtual().factory())
        try {
            val respostas = executor.invokeAll(abertos.map { Callable { avisoBoleto(consulta, it, filial) } },
                prazo.toMillis(), TimeUnit.MILLISECONDS)
            return abertos.zip(respostas).mapNotNull { (adiantamento, resposta) ->
                if (resposta.isCancelled) naoConferido(adiantamento) else resposta.get()
            }
        } finally {
            // sem esperar: a consulta pendurada nao pode segurar a previa
            executor.shutdownNow()
        }
    }

    /**
     * Ha adiantamento valido e nenhum foi cancelado ou devolvido: o saldo so pode ser de uma emissao anterior
     * interrompida no meio das parcelas. Emitir aqui juntaria as parcelas que faltam numa so, no vencimento da
     * primeira (cliente cobrado antes do prazo); o "Equalizar titulos" refaz as parcelas da condicao.
     */
    internal fun bloqueioEmissaoIncompleta(contrato: Contrato, lista: List<AdiantamentoContrato>): String? {
        val validos = lista.filter { it.classe() != ClasseAdiantamento.CANCELADO && it.classe() != ClasseAdiantamento.DEVOLVIDO && !it.ehCreditoDevolucao }
        if (validos.isEmpty()) return null
        val mensagem = "A emissão pode estar incompleta. Peça ao administrador para usar Equalizar títulos."
        val desfeito = lista.any { it.classe() == ClasseAdiantamento.CANCELADO || it.classe() == ClasseAdiantamento.DEVOLVIDO }
        if (!desfeito) return mensagem
        val ultimo = validos.maxOf { it.vencimento() }
        val originais = adiantamentos.vencimentosPelaCondicao(contrato, contrato.total(), classificacao.inicioDaCondicao(contrato))
        check(originais.isNotEmpty()) { "Não foi possível conferir as parcelas da condição de pagamento" }
        val mantidos = lista.filter { it.valorConsiderado().signum() > 0 }
            .map { TituloMantido(it.vencimento(), it.valorConsiderado()) }
        val faltantes = planejarComplementos(originais, mantidos, CarimboPortal.hoje(), transportarVencidas = true)
        return mensagem.takeIf { originais.any { it.dueDate.isAfter(ultimo) } && faltantes.any { it.vencimento.isAfter(ultimo) } }
    }

    /** Cancelado e concluido sem saldo sao so leitura. Nulo so nos testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired
    var saldo: SaldoContratoVendaFuturaService? = null

    /**
     * Parcelas que uma emissao interrompida deixou de gerar: os adiantamentos do contrato sao exatamente as primeiras
     * parcelas da condicao, contada do dia da emissao deles, e o saldo e a soma das que faltam. Emitir so essas termina a
     * emissao. null = nao da para provar (troca, vinculo ou devolucao no meio): vale [bloqueioEmissaoIncompleta].
     */
    internal fun parcelasQueFaltam(contrato: Contrato, todos: List<AdiantamentoContrato>, saldo: BigDecimal,
                                   hoje: LocalDate = CarimboPortal.hoje()): List<ParcelaEmissao>? {
        val lista = todos.filterNot { it.ehCreditoDevolucao }
        if (lista.isEmpty() || lista.any { it.classe() == ClasseAdiantamento.CANCELADO || it.classe() == ClasseAdiantamento.DEVOLVIDO })
            return null
        val emitidas = lista.sortedWith(compareBy({ it.vencimento() }, { it.DocEntry }))
        val inicio = lista.minOf { dataSap(it.DocDate ?: return null) }
        val condicao = adiantamentos.vencimentosPelaCondicao(contrato, contrato.total(), inicio).sortedBy { it.dueDate }
        if (emitidas.size >= condicao.size) return null
        // a parcela emitida numa retomada pode ter passado para o dia seguinte ao da emissao dela
        if (emitidas.zip(condicao).any { (a, p) -> a.DocTotal.compareTo(p.value) != 0 ||
                a.vencimento() !in setOf(p.dueDate, vencimentoNovo(p.dueDate, dataSap(a.DocDate!!))) }) return null
        val faltam = condicao.drop(emitidas.size)
        if (faltam.sumOf { it.value }.compareTo(saldo) != 0) return null
        return faltam.mapIndexed { i, p -> ParcelaEmissao(emitidas.size + i + 1, vencimentoNovo(p.dueDate, hoje).toString(), p.value) }
    }

    fun previa(id: Int): PreviaEmissaoAdiantamento {
        // o que nao depende um do outro roda junto: em sequencia a previa chegava perto do corte do proxy
        val classificados = Leitura { classificacao.classificar(id) }
        val contrato = contratos.getById(id).tryGetValue<Contrato>()
        val lista = classificados.ler()
        val avisos = Leitura { semBoletoNoPrazo(lista, contrato.U_filial) }
        val previa = previaEmissao(contrato.total(), lista)
        var parcelas = listOf<ParcelaEmissao>()
        var retomada = false
        val bloqueio = when {
            contrato.U_status == br.andrew.sap.model.self.vendafutura.Status.cancelado -> "O contrato está cancelado; não é possível gerar adiantamentos"
            previa.saldo <= RESIDUO_ABSORVIDO -> mensagemSemSaldo(previa.saldo)
            saldo?.bloqueio(contrato) != null -> saldo?.bloqueio(contrato)
            else -> try {
                val faltam = parcelasQueFaltam(contrato, lista, previa.saldo)
                retomada = faltam != null
                val incompleta = if (retomada) null else bloqueioEmissaoIncompleta(contrato, lista)
                if (incompleta == null) parcelas = faltam ?: parcelasDoSaldo(contrato, lista, previa.saldo)
                incompleta
            }
                catch (e: Exception) { "Não foi possível conferir as parcelas da emissão; tente novamente." }
        }
        return previa.copy(avisos = avisos.ler(), bloqueio = bloqueio, parcelas = parcelas,
            retomada = retomada)
    }

    private fun parcelasDoSaldo(contrato: Contrato, lista: List<AdiantamentoContrato>, saldo: BigDecimal): List<ParcelaEmissao> =
        adiantamentos.parcelasEmissao(contrato, saldo, vencimentoSaldo(ultimoValido(lista)?.vencimento()))
            .mapIndexed { i, p -> ParcelaEmissao(i + 1, p.dueDate.toString(), p.value) }

    private fun ultimoValido(lista: List<AdiantamentoContrato>): AdiantamentoContrato? = lista.filter {
        it.classe() != ClasseAdiantamento.CANCELADO && it.classe() != ClasseAdiantamento.DEVOLVIDO && !it.ehCreditoDevolucao
    }.maxByOrNull { it.vencimento() }

    private fun mensagemSemSaldo(saldo: BigDecimal): String {
        if (saldo.signum() <= 0) return "O contrato não possui saldo para gerar adiantamentos"
        val documento = if (adiantamentos.boletoAutomatico) "boleto" else "adiantamento"
        return "O saldo de ${saldo.emReais()} é absorvido (até R$ 0,10); não há $documento a gerar"
    }

    /**
     * [operacao] (ate 97 caracteres) vai em cada adiantamento: repetir a mesma operacao nao emite a mesma parcela duas vezes.
     * Falha com codigo: NADA_GRAVADO (nenhum adiantamento), GRAVADO_PARCIAL ou RESULTADO_INCERTO.
     */
    fun emitir(id: Int, saldoConfirmado: BigDecimal? = null, operacao: String? = null): ResultadoEmissaoAdiantamento {
        val andamento = AndamentoOperacao()
        try {
            val avisos = trava.executar(id) { verificar -> emitirSobTrava(id, saldoConfirmado, operacao, andamento, verificar) }
            return ResultadoEmissaoAdiantamento(avisos, andamento.documentos)
        } catch (e: Exception) {
            throw andamento.falha(e, "Confira o contrato e gere os adiantamentos de novo para emitir o que falta.")
        }
    }

    private fun emitirSobTrava(id: Int, saldoConfirmado: BigDecimal?, operacao: String?, andamento: AndamentoOperacao,
                               verificar: () -> Unit): List<String> {
        val contrato = contratos.getById(id).tryGetValue<Contrato>()
        // A rota e um GET aberto ao vendedor: sem isto, contrato cancelado com adiantamentos devolvidos
        // ganhava ODPI e boleto novos.
        require(contrato.U_status != br.andrew.sap.model.self.vendafutura.Status.cancelado) {
            "O contrato está cancelado; não é possível gerar adiantamentos"
        }
        this.saldo?.exigirNaoEncerrado(contrato)
        val lista = classificacao.classificar(id)
        val saldo = previaEmissao(contrato.total(), lista).saldo
        if (saldoConfirmado != null && saldo.compareTo(saldoConfirmado) != 0) {
            val documentos = if (adiantamentos.boletoAutomatico) "boletos" else "adiantamentos"
            throw IllegalStateException("O saldo do contrato mudou; atualize a prévia antes de emitir os $documentos")
        }
        val pendentes = semBoleto(lista, contrato.U_filial)
        if (saldo <= RESIDUO_ABSORVIDO && pendentes.isNotEmpty())
            return pendentes
        require(saldo > RESIDUO_ABSORVIDO) { mensagemSemSaldo(saldo) }
        val ultimoValido = ultimoValido(lista)
        val faltam = parcelasQueFaltam(contrato, lista, saldo)
        if (faltam == null) bloqueioEmissaoIncompleta(contrato, lista)?.let { throw IllegalStateException(it) }
        // com adiantamento valido antes, o que sai agora e o saldo (troca ou devolucao mudou o total)
        val tipo = if (ultimoValido == null || faltam != null) TipoEventoContrato.ADIANTAMENTO_EMITIDO else TipoEventoContrato.SALDO_EMITIDO
        val aoCriar: (Document) -> Unit = {
            andamento.documentos += DocumentoGerado("ADIANTAMENTO", it.docEntry!!, it.docNum?.toIntOrNull())
            historico?.registrar(id, tipo, DocumentoEvento("ODPI", it.docEntry, it.docNum?.toIntOrNull()),
                valor = BigDecimal.valueOf(it.total()), detalhe = "Saldo do contrato na emissão: ${saldo.emReais()}")
        }
        // O servico de adiantamentos verifica a trava antes de gravar a parcela que ainda nao existe.
        val reabertura = lazy { this.saldo?.reabrirSeNecessario(contrato, verificar) }
        val verificarEmissao: () -> Unit = {
            verificar()
            reabertura.value
        }
        return andamento.gravar {
            if (faltam != null)
                adiantamentos.createAdiantamentosParcelas(contrato,
                    faltam.map { PaymentDueDates(it.valor, LocalDate.parse(it.vencimento)) }, aoCriar, verificarEmissao,
                    operacao = operacao, primeira = faltam.first().parcela)
            else adiantamentos.createAdiantamentoBycontrato(contrato, saldo, vencimentoSaldo(ultimoValido?.vencimento()),
                aoCriar = aoCriar, operacao = operacao, verificar = verificarEmissao)
        } + pendentes
    }
}
