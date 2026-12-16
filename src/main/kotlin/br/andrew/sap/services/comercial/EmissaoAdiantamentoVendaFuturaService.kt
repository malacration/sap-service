package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.documents.DownPaymentService
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate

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
)

fun previaEmissao(total: BigDecimal, adiantamentos: List<AdiantamentoContrato>): PreviaEmissaoAdiantamento {
    val linhas = adiantamentos.map {
        AdiantamentoEmissaoResumo(it.DocEntry, it.DocNum, it.vencimento().toString(), it.DocTotal, it.classe(), it.valorConsiderado())
    }
    return PreviaEmissaoAdiantamento(total, total - linhas.sumOf { it.valorConsiderado }, linhas)
}

data class ResultadoEmissaoAdiantamento(val avisos: List<String>)

/**
 * Due date of the balance: the last valid advance's, unless it is already past. Then the contract
 * payment terms apply from today (same rule as the troca): a balance must not be born overdue.
 */
fun vencimentoSaldo(ultimoValido: LocalDate?, hoje: LocalDate = LocalDate.now()): LocalDate? =
    ultimoValido?.takeIf { !it.isBefore(hoje) }

@Service
class EmissaoAdiantamentoVendaFuturaService(
    private val contratos: ContratoVendaFuturaService,
    private val classificacao: AdiantamentoContratoService,
    private val adiantamentos: DownPaymentService,
    private val trava: TravaContratoVendaFutura,
) {
    fun previa(id: Int): PreviaEmissaoAdiantamento {
        val contrato = contratos.getById(id).tryGetValue<Contrato>()
        return previaEmissao(contrato.total(), classificacao.classificar(id))
    }

    fun emitir(id: Int) = trava.executar(id) { verificar ->
        val contrato = contratos.getById(id).tryGetValue<Contrato>()
        val lista = classificacao.classificar(id)
        val saldo = previaEmissao(contrato.total(), lista).saldo
        require(saldo > BigDecimal("0.01")) { "O contrato nao possui saldo para gerar adiantamentos" }
        val vencimento = vencimentoSaldo(lista.firstOrNull {
            it.classe() != ClasseAdiantamento.CANCELADO && it.classe() != ClasseAdiantamento.DEVOLVIDO
        }?.vencimento())
        ResultadoEmissaoAdiantamento(adiantamentos.createAdiantamentoBycontrato(contrato, 0, saldo, vencimento, verificar))
    }
}
