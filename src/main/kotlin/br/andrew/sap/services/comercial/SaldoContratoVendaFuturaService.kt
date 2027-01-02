package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.futura.ItemRetirada
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.comercial.troca.ReservasRetiradaVendaFutura
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Duration
import java.util.concurrent.TimeoutException

/**
 * [entregue] e liquido de devolucao; [aEntregar] negativo = entregue a mais. [aguardandoAutorizacao] = retiradas retidas para
 * autorizacao, que [reservado] nao inclui; nulo = nao lido, e nunca quer dizer zero (so [SaldoContratoVendaFuturaService.paraTela] le).
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
data class SaldoItemContrato(val item: String, val contratado: BigDecimal, val entregue: BigDecimal, val reservado: BigDecimal,
                             val aguardandoAutorizacao: BigDecimal? = null) {
    // o nome padrao do Jackson para este getter e "aentregar"
    @get:JsonProperty("aEntregar")
    val aEntregar: BigDecimal get() = contratado - entregue
}

/**
 * Quanto ainda falta entregar do contrato e o que isso permite (decisao do usuario de 2026-12-22): cancelado, e concluido
 * sem saldo, sao so leitura; entregue ou concluido com saldo volta para aberto se o status nao foi mantido pelo usuario.
 */
@Service
class SaldoContratoVendaFuturaService(
    private val odbc: OdbcClient,
    private val status: StatusContratoVendaFuturaService,
    private val reservas: ReservasRetiradaVendaFutura,
) {
    private val logger = LoggerFactory.getLogger(SaldoContratoVendaFuturaService::class.java)
    internal var prazoAutorizacoes: Duration = Duration.ofSeconds(1)

    /**
     * [itens] com o que [validarRetirada] tambem desconta. Das autorizacoes vem todas as pendentes, e uma ilegivel
     * deste contrato derruba a leitura: a falha ou a demora delas nao pode esconder o saldo, entao o campo fica nulo. O prazo conta
     * do comeco, junto com o saldo: somados, passariam do corte do proxy.
     */
    fun paraTela(contrato: Int): List<SaldoItemContrato> {
        val leitura = Leitura {
            try { reservas.emAutorizacao(contrato) } catch (e: Exception) {
                logger.error("Saldo do contrato [{}]: retiradas aguardando autorizacao nao lidas", contrato, e)
                null
            }
        }
        val itens = itens(contrato)
        if (itens.isEmpty()) return itens
        val pendentes = try { leitura.lerAte(prazoAutorizacoes) } catch (e: TimeoutException) {
            logger.warn("Saldo do contrato [{}]: a leitura das retiradas aguardando autorizacao passou de {} ms", contrato, prazoAutorizacoes.toMillis())
            null
        } ?: return itens
        return itens.map { it.copy(aguardandoAutorizacao = pendentes[it.item] ?: BigDecimal.ZERO) }
    }

    fun itens(contrato: Int): List<SaldoItemContrato> =
        odbc.consultar(SqlResource.carregar("odbc/saldo-itens-contrato.sql"), mapOf("contrato" to contrato), 1000).rows.map {
            SaldoItemContrato(it["Item"].toString(), decimal(it["Contratado"]), decimal(it["Entregue"]), decimal(it["Reservado"]))
        }

    fun temSaldo(contrato: Int) = itens(contrato).any { it.aEntregar >= MINIMO }

    /** Sem item lido, nao: nao da para afirmar que foi entregue. */
    fun tudoEntregue(contrato: Int) = itens(contrato).let { itens -> itens.isNotEmpty() && itens.none { it.aEntregar >= MINIMO } }

    /** Para as previas: por que o contrato nao aceita a acao. Nulo = aceita (reaberto na gravacao, se for o caso). */
    fun bloqueio(contrato: Contrato): String? = when (contrato.U_status) {
        Status.cancelado -> "O contrato está cancelado e não aceita mais alterações."
        Status.concluido -> if (temSaldo(id(contrato))) null
            else "O contrato está concluído, sem saldo a entregar, e não aceita mais alterações."
        else -> null
    }

    /** Entregue ou concluido que ainda tem o que entregar e pode mudar de status. */
    fun deveReabrir(contrato: Contrato) =
        (contrato.U_status == Status.concluido || contrato.U_status == Status.entregue) &&
            !status.mantido(id(contrato)) && temSaldo(id(contrato))

    /** Parado em entregue ou concluido por decisao do usuario: nenhuma acao volta para aberto. */
    fun paradoPorDecisao(contrato: Contrato) =
        (contrato.U_status == Status.concluido || contrato.U_status == Status.entregue) && status.mantido(id(contrato))

    fun exigirNaoEncerrado(contrato: Contrato) {
        bloqueio(contrato)?.let { throw SituacaoRecusadaException(it) }
    }

    /** Sob a trava do contrato, antes de gravar: recusa o contrato encerrado e reabre o que ainda tem saldo. */
    fun exigirAtivo(contrato: Contrato, verificar: () -> Unit) {
        exigirNaoEncerrado(contrato)
        reabrirSeNecessario(contrato, verificar)
    }

    /** Sob a mesma trava da validacao, depois das conferencias e antes da primeira gravacao. */
    fun reabrirSeNecessario(contrato: Contrato, verificar: () -> Unit) {
        if (!deveReabrir(contrato)) return
        verificar()
        status.atualizar(id(contrato), Status.aberto, contrato.U_status, motivo = "ainda há saldo a entregar")
        contrato.U_status = Status.aberto
    }

    /** Retirada: cada linha com quantidade valida, do contrato, e a soma do item dentro do que ainda pode ser retirado. */
    fun validarRetirada(contrato: Contrato, itens: List<ItemRetirada>) {
        exigir(itens.isNotEmpty()) { "Informe os itens da retirada." }
        itens.forEach {
            exigir(it.quantidade.isFinite() && it.quantidade > 0) { "A quantidade de ${it.itemCode} precisa ser maior que zero." }
        }
        val repetida = itens.groupBy { it.itemCode to it.LineId }.entries.firstOrNull { it.value.size > 1 }
        exigir(repetida == null) { "O produto ${repetida?.key?.first} está repetido na retirada; some as quantidades em uma linha." }
        itens.forEach { pedido ->
            val linha = contrato.itens.firstOrNull { it.U_itemCode == pedido.itemCode && it.LineId == pedido.LineId }
                ?: throw PedidoRecusadoException("O produto ${pedido.itemCode} não pertence ao contrato; atualize a página.")
            exigir(BigDecimal(pedido.quantidade.toString()) <= BigDecimal(linha.U_quantity.toString()) + FOLGA) {
                "A quantidade de ${pedido.itemCode} passa da contratada nessa linha (${texto(BigDecimal(linha.U_quantity.toString()))})."
            }
        }
        val saldos = itens(id(contrato)).associateBy { it.item }
        val pendentes = reservas.emAutorizacao(id(contrato))
        itens.groupBy { it.itemCode }.forEach { (item, linhas) ->
            val pedido = linhas.fold(BigDecimal.ZERO) { s, l -> s + BigDecimal(l.quantidade.toString()) }
            val saldo = saldos[item] ?: throw IllegalStateException("Não foi possível conferir o saldo de $item no contrato.")
            val reservado = saldo.reservado + (pendentes[item] ?: BigDecimal.ZERO)
            val disponivel = (saldo.aEntregar - reservado).max(BigDecimal.ZERO)
            exigir(pedido <= disponivel + FOLGA) {
                "Não é possível retirar ${texto(pedido)} de $item: disponível ${texto(disponivel)} " +
                    "(contratado ${texto(saldo.contratado)}, entregue ${texto(saldo.entregue)}" +
                    (if (reservado.signum() > 0) ", já em outra retirada ${texto(reservado)}" else "") + ")."
            }
        }
    }

    /**
     * Venda por uma rota geral com o numero do contrato: a mesma conta de [validarRetirada], por item. Produto fora do contrato nao tem
     * saldo nenhum. [aprovando]: a propria autorizacao esta entre as pendentes, entao elas ficam fora da conta.
     */
    fun exigirSaldo(contrato: Int, vendido: Map<String, BigDecimal>, aprovando: Boolean = false) {
        if (vendido.isEmpty()) return
        val saldos = itens(contrato).associateBy { it.item }
        val pendentes = if (aprovando) emptyMap() else reservas.emAutorizacao(contrato)
        vendido.forEach { (item, quantidade) ->
            val saldo = saldos[item] ?: throw SituacaoRecusadaException("O produto $item não pertence ao contrato $contrato.")
            val livre = (saldo.aEntregar - saldo.reservado - (pendentes[item] ?: BigDecimal.ZERO)).max(BigDecimal.ZERO)
            if (quantidade > livre + FOLGA) throw SituacaoRecusadaException(
                "O contrato $contrato não tem saldo para ${texto(quantidade)} de $item: saldo livre ${texto(livre)}.")
        }
    }

    private inline fun exigir(condicao: Boolean, mensagem: () -> String) {
        if (!condicao) throw PedidoRecusadoException(mensagem())
    }

    private fun id(contrato: Contrato) = contrato.DocEntry ?: throw IllegalStateException("Contrato sem DocEntry")
    private fun decimal(valor: Any?) = requireNotNull(valor) { "Saldo do contrato sem valor" }.toString().toBigDecimal()
    private fun texto(v: BigDecimal) = v.stripTrailingZeros().toPlainString().replace('.', ',')

    companion object {
        private val MINIMO = BigDecimal("0.0001")
        /** Ruido do Double da quantidade, menor que o MINIMO. */
        private val FOLGA = BigDecimal("0.00001")
    }
}
