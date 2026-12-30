package br.andrew.sap.services.comercial

import java.math.BigDecimal

/** A snapshot must come from a fresh SAP read immediately before the atomic batch. */
data class CandidatoVinculo(
    val docEntry: Int,
    val cliente: String,
    val filial: Int,
    val invoice: Boolean,
    val cancelado: Boolean,
    val devolvido: Boolean,
    val total: BigDecimal,
    val pago: BigDecimal,
    val parcelasQuitadas: Boolean,
    val apropriado: BigDecimal,
    val conciliadoForaRecebimento: Boolean,
    val contratoAtual: Int?,
    val outroPedidoAberto: Boolean,
    val contaControle: String,
    /** Conta a receber do cadastro do cliente (OCRD.DebPayAcct): o SAP a usa em todo adiantamento e entrega dele, inclusive os do contrato. */
    val contaCliente: String,
)

data class ContextoVinculo(
    val contrato: Int,
    val cliente: String,
    val filial: Int,
    val saldoNecessario: BigDecimal,
    val contratoPermitido: Boolean,
    val tolerancia: BigDecimal,
    val spreadMaximo: BigDecimal,
) {
    init {
        require(tolerancia >= BigDecimal.ZERO && tolerancia <= spreadMaximo)
        require(cliente.isNotBlank())
    }
}

data class ElegibilidadeVinculo(val motivos: List<String>, val diferenca: BigDecimal) {
    val elegivel: Boolean get() = motivos.isEmpty()
}

fun avaliarCandidatoVinculo(candidato: CandidatoVinculo, contexto: ContextoVinculo): ElegibilidadeVinculo {
    val motivos = mutableListOf<String>()
    if (!contexto.contratoPermitido) motivos += "Contrato não permite vínculo"
    if (candidato.cliente != contexto.cliente || candidato.filial != contexto.filial) motivos += "Cliente ou filial diferente"
    if (!candidato.invoice || candidato.cancelado) motivos += "Tipo ou situação inválida"
    if (candidato.total <= BigDecimal.ZERO) motivos += "Valor de adiantamento inválido"
    if (candidato.devolvido) motivos += "Adiantamento devolvido"
    if (candidato.pago < candidato.total - BigDecimal("0.01") || !candidato.parcelasQuitadas) motivos += "Adiantamento não quitado"
    if (candidato.apropriado > BigDecimal.ZERO || candidato.conciliadoForaRecebimento) motivos += "Adiantamento já utilizado"
    if (candidato.contratoAtual != null && candidato.contratoAtual != contexto.contrato) motivos += "Adiantamento vinculado a outro contrato"
    if (candidato.outroPedidoAberto) motivos += "Adiantamento vinculado a outro pedido aberto"
    // Nunca a venda-futura.conta-controle: essa e a redutora, onde fica a apropriacao, e nenhum adiantamento nasce nela.
    if (candidato.contaCliente.isBlank() || candidato.contaControle != candidato.contaCliente) motivos += "Conta de controle diferente"
    val diferenca = contexto.saldoNecessario - candidato.total
    if (diferenca < BigDecimal.ZERO || diferenca > contexto.tolerancia) motivos += "Valor diferente do saldo permitido"
    return ElegibilidadeVinculo(motivos, diferenca)
}

data class AdiantamentoParaSubstituir(
    val cancelado: Boolean,
    val devolvido: Boolean,
    val aberto: Boolean,
    val pago: BigDecimal,
    val pagoCabecalho: BigDecimal,
    val pagoParcelas: BigDecimal,
    val parcelasVerificadas: Boolean,
    val apropriado: BigDecimal,
    val conciliado: Boolean,
    val bankplusVerificado: Boolean,
    val boletosStatus: List<String?>,
)

fun avaliarAdiantamentoParaSubstituir(antigo: AdiantamentoParaSubstituir): List<String> = buildList {
    if (antigo.cancelado || antigo.devolvido || !antigo.aberto) add("Adiantamento não está aberto")
    if (antigo.pago.compareTo(BigDecimal.ZERO) != 0 || antigo.pagoCabecalho.compareTo(BigDecimal.ZERO) != 0 ||
        antigo.pagoParcelas.compareTo(BigDecimal.ZERO) != 0) add("Adiantamento possui pagamento")
    if (!antigo.parcelasVerificadas) add("Parcelas não puderam ser verificadas")
    if (antigo.apropriado.compareTo(BigDecimal.ZERO) != 0 || antigo.conciliado) add("Adiantamento já utilizado")
    if (!antigo.bankplusVerificado || antigo.boletosStatus.any { it?.trim()?.equals("Cancelado", ignoreCase = true) != true }) add("Boleto bancário não cancelado ou não verificado")
}
