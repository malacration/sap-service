package br.andrew.sap.services.comercial

import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.security.liberacao.Solicitante
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit

data class TituloMantido(val vencimento: LocalDate, val valor: BigDecimal)
data class ParcelaEqualizacao(val parcela: Int, val vencimento: LocalDate, val valor: BigDecimal)
data class PlanoEqualizacao(val parcelas: List<ParcelaEqualizacao>, val sobraVencida: BigDecimal)

private val CENTAVO = BigDecimal("0.01")

/**
 * Plano do "equalizar titulos": cada parcela original da condicao recebe o que falta para chegar ao valor dela.
 *
 * - Cada titulo mantido (com pagamento) conta para a parcela de vencimento planejado mais proximo do dele
 *   (empate: a anterior). A parcela com titulo vence na data do titulo; sem titulo, na planejada.
 * - O que falta numa parcela ja vencida passa para a proxima: titulo novo nao nasce vencido. O que sobra
 *   vencido depois da ultima volta em [PlanoEqualizacao.sobraVencida] (quem chama emite pela condicao a partir de hoje).
 * - Titulo acima da parcela abate das seguintes; o excesso que nao couber abate das parcelas novas, da ultima para tras.
 *
 * Ex.: 15 mil em 3x5 mil, mantidos 5 mil (1a) e 3 mil (2a) -> 2 mil no vencimento da 2a e 5 mil na 3a.
 */
fun planejarEqualizacao(originais: List<PaymentDueDates>, mantidos: List<TituloMantido>, hoje: LocalDate): PlanoEqualizacao {
    require(originais.isNotEmpty()) { "Condicao de pagamento sem parcelas" }
    val porParcela = mantidos.groupBy { t ->
        originais.indices.minWith(compareBy({ Math.abs(ChronoUnit.DAYS.between(originais[it].dueDate, t.vencimento)) }, { it }))
    }
    val novas = mutableListOf<ParcelaEqualizacao>()
    var transporte = BigDecimal.ZERO
    originais.forEachIndexed { i, original ->
        val titulos = porParcela[i].orEmpty()
        val vencimento = titulos.maxOfOrNull { it.vencimento } ?: original.dueDate
        val falta = original.value - titulos.sumOf { it.valor } + transporte
        transporte = if (falta < CENTAVO || vencimento.isBefore(hoje)) falta
        else { novas += ParcelaEqualizacao(i + 1, vencimento, falta); BigDecimal.ZERO }
    }
    var excesso = transporte.negate()
    while (excesso.signum() > 0 && novas.isNotEmpty()) {
        val ultima = novas.removeAt(novas.lastIndex)
        if (ultima.valor > excesso) novas += ultima.copy(valor = ultima.valor - excesso)
        excesso -= ultima.valor
    }
    return PlanoEqualizacao(novas, if (transporte >= CENTAVO) transporte else BigDecimal.ZERO)
}

data class TituloEqualizacao(val docEntry: Int, val docNum: Int, val vencimento: String, val valor: BigDecimal, val classe: ClasseAdiantamento)
data class NovoTituloEqualizacao(val vencimento: LocalDate, val valor: BigDecimal)
data class PreviaEqualizacao(
    val total: BigDecimal,
    val mantidos: List<TituloEqualizacao>,
    val cancelar: List<TituloEqualizacao>,
    val novos: List<NovoTituloEqualizacao>,
    val bloqueios: List<String>,
)

/**
 * "Equalizar titulos financeiros" (so admin): refaz os adiantamentos do contrato para fechar com o total dele.
 * Cancela (devolucao do adiantamento, o mesmo fluxo do botao "Devolver") todo adiantamento sem pagamento; se
 * algum deles tem boleto ativo no BankPlus, nada e feito. Os com pagamento ficam e os novos completam as
 * parcelas originais (planejarEqualizacao). Diferente do "Gerar adiantamentos", que so emite o saldo em um titulo.
 */
@Service
class EqualizacaoTitulosVendaFuturaService(
    private val contratos: ContratoVendaFuturaService,
    private val classificacao: AdiantamentoContratoService,
    private val adiantamentos: DownPaymentService,
    private val boletos: StatusBoletoAdiantamentoService,
    private val devolucao: DevolucaoAdiantamentoService,
    private val trava: TravaContratoVendaFutura,
) {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    private val logger = LoggerFactory.getLogger(EqualizacaoTitulosVendaFuturaService::class.java)

    fun previa(id: Int, hoje: LocalDate = LocalDate.now()): PreviaEqualizacao {
        val contrato = contratos.getById(id).tryGetValue<Contrato>()
        val titulos = classificacao.classificar(id).filter { it.classe() != ClasseAdiantamento.CANCELADO }
        val cancelar = titulos.filter { it.classe() == ClasseAdiantamento.ABERTO }
        val mantidos = titulos.filter { it.classe() != ClasseAdiantamento.ABERTO && it.valorConsiderado().signum() > 0 }
        val bloqueios = mutableListOf<String>()
        if (contrato.U_status == Status.cancelado) bloqueios += "Contrato cancelado"
        cancelar.forEach { a ->
            try {
                boletos.consultar(a.DocEntry, contrato.U_filial)
                    .filter { it.status?.trim()?.equals("Cancelado", true) != true }
                    .forEach { bloqueios += "Adiantamento Nº ${a.DocNum}: boleto ativo no banco (${it.status ?: "status desconhecido"}, " +
                        "nosso numero ${it.nossoNumero ?: "-"}). Peca o cancelamento na cobranca e tente de novo." }
            } catch (e: Exception) {
                bloqueios += "Adiantamento Nº ${a.DocNum}: nao foi possivel consultar o boleto no BankPlus (${e.message})"
            }
        }
        val originais = adiantamentos.vencimentosPelaCondicao(contrato, contrato.total(), LocalDate.parse(contrato.U_dataCriacao.take(10)))
        val plano = planejarEqualizacao(originais, mantidos.map { TituloMantido(it.vencimento(), it.valorConsiderado()) }, hoje)
        val sobra = if (plano.sobraVencida.signum() > 0) adiantamentos.vencimentosPelaCondicao(contrato, plano.sobraVencida, hoje) else listOf()
        fun resumo(a: AdiantamentoContrato) = TituloEqualizacao(a.DocEntry, a.DocNum, a.vencimento().toString(), a.valorConsiderado(), a.classe())
        return PreviaEqualizacao(contrato.total(), mantidos.map(::resumo),
            cancelar.map { resumo(it).copy(valor = it.DocTotal) },
            plano.parcelas.map { NovoTituloEqualizacao(it.vencimento, it.valor) } + sobra.map { NovoTituloEqualizacao(it.dueDate, it.value) },
            bloqueios)
    }

    /** Corpo do job (ExecutorOperacoesVendaFutura). Cada devolucao toma a trava do contrato; a emissao toma de novo. */
    fun executar(id: Int, solicitante: Solicitante): List<DocumentoGerado> {
        val inicial = previa(id)
        check(inicial.bloqueios.isEmpty()) { inicial.bloqueios.joinToString("; ") }
        check(inicial.cancelar.isNotEmpty() || inicial.novos.isNotEmpty()) { "Os titulos do contrato ja estao equalizados" }
        val gerados = inicial.cancelar.flatMap { devolucao.executar(id, it.docEntry, solicitante) }.toMutableList()
        trava.executar(id) trava@{ verificar ->
            val previa = previa(id)
            check(previa.cancelar.isEmpty()) { "Surgiu adiantamento sem pagamento durante a equalizacao; gere a previa de novo" }
            if (previa.novos.isEmpty()) return@trava
            val contrato = contratos.getById(id).tryGetValue<Contrato>()
            val semBoleto = mutableSetOf<Int>()
            adiantamentos.createAdiantamentosParcelas(contrato, previa.novos.map { PaymentDueDates(it.valor, it.vencimento) },
                aoCriar = {
                    gerados += DocumentoGerado("ADIANTAMENTO", it.docEntry!!, it.docNum?.toIntOrNull())
                    historico?.registrar(id, TipoEventoContrato.SALDO_EMITIDO, DocumentoEvento("ODPI", it.docEntry, it.docNum?.toIntOrNull()),
                        valor = BigDecimal.valueOf(it.total()), detalhe = "Equalizacao dos titulos financeiros")
                },
                verificar = verificar,
                aoFalharBoleto = { semBoleto += it.docEntry!! })
            gerados.replaceAll { if (it.tipo == "ADIANTAMENTO" && it.docEntry in semBoleto) it.copy(tipo = "ADIANTAMENTO_SEM_BOLETO") else it }
        }
        logger.info("Contrato {} equalizado por {}: {}", id, solicitante.nome, gerados)
        return gerados
    }

    companion object {
        fun operacao(contrato: Int, agora: java.time.LocalDateTime = java.time.LocalDateTime.now()) =
            "equalizar-$contrato-${agora.withSecond(0).withNano(0)}"
    }
}
