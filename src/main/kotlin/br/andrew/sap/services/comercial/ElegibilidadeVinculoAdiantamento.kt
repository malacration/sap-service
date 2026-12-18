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
)

data class ContextoVinculo(
    val contrato: Int,
    val cliente: String,
    val filial: Int,
    val contaControle: String,
    val saldoNecessario: BigDecimal,
    val contratoPermitido: Boolean,
    val tolerancia: BigDecimal,
    val spreadMaximo: BigDecimal,
) {
    init {
        require(tolerancia >= BigDecimal.ZERO && tolerancia <= spreadMaximo)
        require(cliente.isNotBlank() && contaControle.isNotBlank())
    }
}

data class ElegibilidadeVinculo(val motivos: List<String>, val diferenca: BigDecimal) {
    val elegivel: Boolean get() = motivos.isEmpty()
}

fun avaliarCandidatoVinculo(candidato: CandidatoVinculo, contexto: ContextoVinculo): ElegibilidadeVinculo {
    val motivos = mutableListOf<String>()
    if (!contexto.contratoPermitido) motivos += "Contrato nao permite vinculo"
    if (candidato.cliente != contexto.cliente || candidato.filial != contexto.filial) motivos += "Cliente ou filial diferente"
    if (!candidato.invoice || candidato.cancelado) motivos += "Tipo ou situacao invalida"
    if (candidato.total <= BigDecimal.ZERO) motivos += "Valor de adiantamento invalido"
    if (candidato.devolvido) motivos += "Adiantamento devolvido"
    if (candidato.pago < candidato.total - BigDecimal("0.01") || !candidato.parcelasQuitadas) motivos += "Adiantamento nao quitado"
    if (candidato.apropriado > BigDecimal.ZERO || candidato.conciliadoForaRecebimento) motivos += "Adiantamento ja utilizado"
    if (candidato.contratoAtual != null && candidato.contratoAtual != contexto.contrato) motivos += "Adiantamento vinculado a outro contrato"
    if (candidato.outroPedidoAberto) motivos += "Adiantamento vinculado a outro pedido aberto"
    if (candidato.contaControle != contexto.contaControle) motivos += "Conta de controle diferente"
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
    val pixValido: Boolean,
)

fun avaliarAdiantamentoParaSubstituir(antigo: AdiantamentoParaSubstituir): List<String> = buildList {
    if (antigo.cancelado || antigo.devolvido || !antigo.aberto) add("Adiantamento nao esta aberto")
    if (antigo.pago.compareTo(BigDecimal.ZERO) != 0 || antigo.pagoCabecalho.compareTo(BigDecimal.ZERO) != 0 ||
        antigo.pagoParcelas.compareTo(BigDecimal.ZERO) != 0) add("Adiantamento possui pagamento")
    if (!antigo.parcelasVerificadas) add("Parcelas nao puderam ser verificadas")
    if (antigo.apropriado.compareTo(BigDecimal.ZERO) != 0 || antigo.conciliado) add("Adiantamento ja utilizado")
    if (!antigo.bankplusVerificado || antigo.boletosStatus.any { it?.trim()?.equals("Cancelado", ignoreCase = true) != true }) add("Boleto bancario nao cancelado ou nao verificado")
    if (antigo.pixValido) add("PIX ainda valido")
}
