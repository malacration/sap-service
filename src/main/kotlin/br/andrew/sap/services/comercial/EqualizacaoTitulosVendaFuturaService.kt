package br.andrew.sap.services.comercial

import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.model.payment.PaymentDueDates
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.comercial.devolucao.PreviaDivergenteException
import br.andrew.sap.services.comercial.devolucao.v2.PlanoApropriacao
import br.andrew.sap.services.comercial.operacao.AndamentoOperacao
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.security.liberacao.Solicitante
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

data class TituloMantido(val vencimento: LocalDate, val valor: BigDecimal)
data class ParcelaEqualizacao(val parcela: Int, val vencimento: LocalDate, val valor: BigDecimal)

/**
 * Cada parcela original da condição recebe o complemento no próprio vencimento, mesmo se já estiver vencida.
 *
 * - Cada título mantido conta para a parcela cujo vencimento original é mais próximo do dele
 *   (empate: a anterior). Com títulos mantidos na parcela, vale o mais tardio dos vencimentos deles.
 * - Falta de até [RESIDUO_ABSORVIDO] passa para a próxima parcela ou é absorvida no fim.
 * - Título acima da parcela cobre primeiro as parcelas anteriores já vencidas e ainda descobertas, da mais antiga para a mais nova: um
 *   título que juntou parcelas não pode fazer uma delas nascer vencida outra vez. O resto abate das seguintes, e o que sobrar no fim,
 *   das parcelas novas, da última para trás.
 *
 * Ex.: 15 mil em 3x5 mil, mantidos 5 mil (1ª) e 3 mil (2ª) → 2 mil no vencimento da 2ª e 5 mil na 3ª.
 */
fun planejarEqualizacao(originais: List<PaymentDueDates>, mantidos: List<TituloMantido>, hoje: LocalDate): List<ParcelaEqualizacao> =
    planejarComplementos(originais, mantidos, hoje, transportarVencidas = false)

/**
 * [transportarVencidas] conserva o cálculo de parcelas faltantes de "Gerar adiantamentos": a falta da parcela vencida vai para a seguinte
 * e o excesso não volta para as anteriores.
 */
internal fun planejarComplementos(
    originais: List<PaymentDueDates>,
    mantidos: List<TituloMantido>,
    hoje: LocalDate,
    transportarVencidas: Boolean,
): List<ParcelaEqualizacao> {
    require(originais.isNotEmpty()) { "Condição de pagamento sem parcelas" }
    val porParcela = mantidos.groupBy { t ->
        originais.indices.minWith(compareBy({ Math.abs(ChronoUnit.DAYS.between(originais[it].dueDate, t.vencimento)) }, { it }))
    }
    val novas = mutableListOf<ParcelaEqualizacao>()
    var transporte = BigDecimal.ZERO
    originais.forEachIndexed { i, original ->
        val titulos = porParcela[i].orEmpty()
        val vencimento = titulos.maxOfOrNull { it.vencimento } ?: original.dueDate
        val falta = original.value - titulos.sumOf { it.valor } + transporte
        transporte = if (falta <= RESIDUO_ABSORVIDO || (transportarVencidas && vencimento.isBefore(hoje))) {
            falta
        } else {
            novas += ParcelaEqualizacao(i + 1, vencimento, falta)
            BigDecimal.ZERO
        }
        if (!transportarVencidas && transporte.signum() < 0)
            transporte = cobrirVencidas(novas, transporte.negate()) { originais[it.parcela - 1].dueDate.isBefore(hoje) }
    }
    var excesso = transporte.negate()
    while (excesso.signum() > 0 && novas.isNotEmpty()) {
        val ultima = novas.removeAt(novas.lastIndex)
        if (ultima.valor - excesso > RESIDUO_ABSORVIDO) novas += ultima.copy(valor = ultima.valor - excesso)
        excesso -= ultima.valor
    }
    return novas
}

/** Abate [excesso] das parcelas novas já vencidas, da mais antiga em diante. Volta o que passa para a frente: excesso é negativo; resíduo, positivo. */
private fun cobrirVencidas(novas: MutableList<ParcelaEqualizacao>, excesso: BigDecimal, vencida: (ParcelaEqualizacao) -> Boolean): BigDecimal {
    var transporte = excesso.negate()
    while (transporte.signum() < 0) {
        val i = novas.indexOfFirst(vencida)
        if (i < 0) break
        val falta = novas[i].valor + transporte
        if (falta > RESIDUO_ABSORVIDO) {
            novas[i] = novas[i].copy(valor = falta)
            return BigDecimal.ZERO
        }
        novas.removeAt(i)
        transporte = falta
    }
    return transporte
}

private val DATA_AVISO_EQUALIZACAO = DateTimeFormatter.ofPattern("dd/MM/uuuu")

data class TituloEqualizacao(val docEntry: Int, val docNum: Int, val vencimento: String, val valor: BigDecimal, val classe: ClasseAdiantamento)
/** [vencimento] em ISO (yyyy-MM-dd). */
data class NovoTituloEqualizacao(val vencimento: String, val valor: BigDecimal)
data class PreviaEqualizacao(
    val total: BigDecimal,
    val mantidos: List<TituloEqualizacao>,
    val cancelar: List<TituloEqualizacao>,
    val novos: List<NovoTituloEqualizacao>,
    val bloqueios: List<String>,
    /** Uma equalizacao anterior parou no meio; confirmar termina aquela. */
    val retomada: Boolean = false,
    /** Volta na confirmacao: se o contrato mudar ate la, a operacao recusa com PREVIA_DIVERGENTE. */
    val assinatura: String = "",
    /** Nao impedem; a tela mostra na confirmacao. */
    val avisos: List<String> = listOf(),
)

/**
 * "Equalizar titulos financeiros" (so admin): refaz os adiantamentos do contrato para fechar com o total dele.
 * Cancela (devolucao do adiantamento, o mesmo fluxo do botao "Devolver") todo adiantamento sem pagamento; se
 * algum deles tem boleto ativo no BankPlus, nada e feito. Os com pagamento ficam e os novos completam as
 * parcelas originais, inclusive as vencidas ([planejarEqualizacao]).
 *
 * Uma trava so, do comeco ao fim. O plano e gravado antes da primeira devolucao ([PlanosEqualizacaoService]) e cada
 * adiantamento novo leva a parcela dele: se a operacao parar no meio, a proxima termina o mesmo plano, sem devolver nem
 * emitir em dobro. As datas gravadas continuam valendo na retomada, inclusive para planos da regra anterior.
 * Se o contrato mudou nesse meio tempo, o plano antigo e abandonado e vale uma previa nova.
 */
@Service
class EqualizacaoTitulosVendaFuturaService(
    private val contratos: ContratoVendaFuturaService,
    private val classificacao: AdiantamentoContratoService,
    private val adiantamentos: DownPaymentService,
    private val boletos: StatusBoletoAdiantamentoService,
    private val devolucao: DevolucaoAdiantamentoService,
    private val planos: PlanosEqualizacaoService,
    private val saldo: SaldoContratoVendaFuturaService,
    private val trava: TravaContratoVendaFutura,
) {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    private val logger = LoggerFactory.getLogger(EqualizacaoTitulosVendaFuturaService::class.java)

    private class Analise(val contrato: Contrato, val previa: PreviaEqualizacao, val pendente: PlanoEqualizacaoGravado?)

    fun previa(id: Int, hoje: LocalDate = CarimboPortal.hoje()): PreviaEqualizacao = analisar(id, hoje).previa

    private fun analisar(id: Int, hoje: LocalDate): Analise {
        val contrato = contratos.getById(id).tryGetValue<Contrato>()
        val titulos = classificacao.classificar(id).filter { it.classe() != ClasseAdiantamento.CANCELADO }
        val pendente = planoPendente(contrato, id, titulos)
        val cancelar = if (pendente != null) titulos.filter { it.DocEntry in pendente.first.devolver }
            else titulos.filter { it.classe() == ClasseAdiantamento.ABERTO }
        val mantidos = (titulos - cancelar.toSet()).filter { it.valorConsiderado().signum() > 0 }
        val novos = pendente?.second ?: planoNovo(contrato, mantidos, hoje)
        val bloqueios = mutableListOf<String>()
        saldo.bloqueio(contrato)?.let { bloqueios += it }
        bloqueios += devolucao.bloqueiosDoBanco(cancelar, contrato.U_filial)
        fun resumo(a: AdiantamentoContrato) = TituloEqualizacao(a.DocEntry, a.DocNum, a.vencimento().toString(), a.valorConsiderado(), a.classe())
        val assinatura = PlanoApropriacao.hash(listOf(id, contrato.total().stripTrailingZeros().toPlainString(),
            pendente?.first?.operacao ?: "novo", cancelar.map { it.DocEntry }.sorted(),
            mantidos.sortedBy { it.DocEntry }.map { "${it.DocEntry}=${it.valorConsiderado().stripTrailingZeros().toPlainString()}" },
            novos.map { "${it.vencimento}=${it.valor.stripTrailingZeros().toPlainString()}" }).joinToString("|"))
        return Analise(contrato, PreviaEqualizacao(contrato.total(), mantidos.map(::resumo),
            cancelar.map { resumo(it).copy(valor = it.DocTotal) }, novos, bloqueios, pendente != null, assinatura,
            classificacao.avisosDoPix(id, cancelar.map { it.DocEntry }) +
                listOfNotNull(avisoVencidos(novos, hoje), avisoAumentoVencido(novos, cancelar, hoje))), pendente?.first)
    }

    private fun avisoVencidos(novos: List<NovoTituloEqualizacao>, hoje: LocalDate): String? {
        val vencidos = novos.map { LocalDate.parse(it.vencimento) }.filter { it.isBefore(hoje) }
        if (vencidos.isEmpty()) return null
        val datas = vencidos.distinct().sorted().map { it.format(DATA_AVISO_EQUALIZACAO) }
        val textoDatas = if (datas.size == 1) datas.single() else datas.dropLast(1).joinToString(", ") + " e " + datas.last()
        val quantidade = if (vencidos.size == 1) "1 título novo já nasce vencido" else "${vencidos.size} títulos novos já nascem vencidos"
        return "$quantidade ($textoDatas)."
    }

    /**
     * Titulo novo pode nascer vencido (decisao do usuario de 2026-12-30): isto so avisa, nunca impede. Compara o que nasce vencido com o que
     * ja estava vencido nos titulos devolvidos, qualquer que seja a data de cada um.
     */
    private fun avisoAumentoVencido(novos: List<NovoTituloEqualizacao>, cancelar: List<AdiantamentoContrato>, hoje: LocalDate): String? {
        val aumento = novos.filter { LocalDate.parse(it.vencimento).isBefore(hoje) }.sumOf { it.valor } -
            cancelar.filter { it.vencimento().isBefore(hoje) }.sumOf { it.DocTotal - it.Pago }
        if (aumento <= RESIDUO_ABSORVIDO) return null
        return "Esta equalização aumenta em ${aumento.emReais()} o valor vencido deste cliente. Confira com o financeiro antes de confirmar."
    }

    private fun planoNovo(contrato: Contrato, mantidos: List<AdiantamentoContrato>, hoje: LocalDate): List<NovoTituloEqualizacao> {
        val originais = adiantamentos.vencimentosPelaCondicao(contrato, contrato.total(), classificacao.inicioDaCondicao(contrato))
        return planejarEqualizacao(originais, mantidos.map { TituloMantido(it.vencimento(), it.valorConsiderado()) }, hoje)
            .map { NovoTituloEqualizacao(it.vencimento.toString(), it.valor) }
    }

    /**
     * O ultimo plano gravado e o que falta emitir dele. null = terminou, ou nao cabe mais no contrato: total ou titulos
     * mantidos diferentes, titulo a devolver que recebeu pagamento, titulo do plano devolvido ou fora do contrato.
     * Parcela vencida nao invalida o plano.
     */
    private fun planoPendente(contrato: Contrato, id: Int,
                              titulos: List<AdiantamentoContrato>): Pair<PlanoEqualizacaoGravado, List<NovoTituloEqualizacao>>? {
        val plano = planos.ultimo(id) ?: return null
        val emitidos = planos.emitidos(plano)
        val faltam = plano.novos.filterIndexed { i, _ -> (i + 1) !in emitidos }
        val aDevolver = titulos.filter { it.DocEntry in plano.devolver }
        if (faltam.isEmpty() && aDevolver.isEmpty()) return null
        val mantido = titulos.filter { it.DocEntry !in plano.devolver && it.DocEntry !in emitidos.values }.sumOf { it.valorConsiderado() }
        val cabe = contrato.total().compareTo(plano.total) == 0 && mantido.compareTo(plano.mantido) == 0 &&
            aDevolver.all { it.classe() == ClasseAdiantamento.ABERTO } &&
            // devolvido direto no SAP continua no contrato, mas nao cobra mais a parcela dele
            emitidos.values.all { e -> titulos.any { it.DocEntry == e && it.classe() != ClasseAdiantamento.DEVOLVIDO } }
        if (!cabe) {
            logger.warn("Contrato {}: a equalizacao {} parou no meio e o contrato mudou; vale uma previa nova", id, plano.operacao)
            return null
        }
        return plano to faltam
    }

    /** Corpo do job (ExecutorOperacoesVendaFutura). [assinatura] = a da previa confirmada; null = tela antiga. */
    fun executar(id: Int, solicitante: Solicitante, assinatura: String? = null): List<DocumentoGerado> {
        val andamento = AndamentoOperacao()
        val gerados = andamento.documentos
        try {
            trava.executar(id) { verificar ->
                val hoje = CarimboPortal.hoje()
                val analise = analisar(id, hoje)
                val previa = analise.previa
                if (assinatura != null && assinatura != previa.assinatura)
                    throw PreviaDivergenteException("Os títulos do contrato mudaram desde a confirmação; nada foi gravado. Confira a prévia nova.")
                check(previa.bloqueios.isEmpty()) { previa.bloqueios.joinToString("; ") }
                check(previa.cancelar.isNotEmpty() || previa.novos.isNotEmpty()) { "Os títulos do contrato já estão equalizados" }
                previa.cancelar.forEach { devolucao.conferir(id, it.docEntry) }
                saldo.exigirAtivo(analise.contrato, verificar)
                verificar()
                val plano = analise.pendente ?: planos.gravar(id, previa.total, previa.mantidos.sumOf { it.valor },
                    previa.cancelar.map { it.docEntry }, previa.novos)
                previa.cancelar.forEach {
                    gerados += andamento.gravar { devolucao.executarSobTrava(id, it.docEntry, solicitante, verificar) }
                }
                // Envia o plano inteiro para manter as marcas de parcela que identificam títulos já emitidos.
                if (previa.novos.isNotEmpty()) andamento.gravar { emitir(id, analise.contrato, plano.novos, plano.operacao, gerados, verificar) }
            }
        } catch (e: Exception) {
            throw andamento.falha(e, "Abra Equalizar títulos de novo para terminar.")
        }
        logger.info("Contrato {} equalizado por {}: {}", id, solicitante.nome, gerados)
        return gerados
    }

    private fun emitir(id: Int, contrato: Contrato, novos: List<NovoTituloEqualizacao>, operacao: String,
                       gerados: MutableList<DocumentoGerado>, verificar: () -> Unit) {
        val semBoleto = mutableSetOf<Int>()
        adiantamentos.createAdiantamentosParcelas(contrato, novos.map { PaymentDueDates(it.valor, LocalDate.parse(it.vencimento)) },
            aoCriar = {
                gerados += DocumentoGerado("ADIANTAMENTO", it.docEntry!!, it.docNum?.toIntOrNull())
                historico?.registrar(id, TipoEventoContrato.SALDO_EMITIDO, DocumentoEvento("ODPI", it.docEntry, it.docNum?.toIntOrNull()),
                    valor = BigDecimal.valueOf(it.total()), detalhe = "Equalização dos títulos financeiros")
            },
            verificar = verificar,
            aoFalharBoleto = { semBoleto += it.docEntry!! },
            operacao = operacao,
            // De uma tentativa anterior: com registro automático, só avisa se o boleto faltou.
            aoEncontrar = {
                gerados += DocumentoGerado("ADIANTAMENTO", it.docEntry!!, it.docNum?.toIntOrNull())
                if (adiantamentos.boletoAutomatico && !temBoleto(it.docEntry!!, contrato.U_filial)) semBoleto += it.docEntry!!
            })
        gerados.replaceAll { if (it.tipo == "ADIANTAMENTO" && it.docEntry in semBoleto) it.copy(tipo = "ADIANTAMENTO_SEM_BOLETO") else it }
    }

    private fun temBoleto(docEntry: Int, filial: Int) = try {
        boletos.consultar(docEntry, filial).any { !it.nossoNumero.isNullOrBlank() }
    } catch (e: Exception) {
        logger.warn("Nao foi possivel conferir o boleto do adiantamento {}", docEntry, e)
        false
    }

    companion object {
        /** Id do job; a marca gravada nos adiantamentos e a de [PlanosEqualizacaoService]. Duas previas confirmadas no mesmo minuto sao duas operacoes; o clique repetido da mesma previa e uma so. */
        fun operacao(contrato: Int, assinatura: String?, agora: java.time.LocalDateTime = CarimboPortal.agora()) =
            "equalizar-$contrato-${agora.withSecond(0).withNano(0)}" + assinatura?.let { "-" + br.andrew.sap.infrastructure.sha256Hex(it).take(12) }.orEmpty()
    }
}
