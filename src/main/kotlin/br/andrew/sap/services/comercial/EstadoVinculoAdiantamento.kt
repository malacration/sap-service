package br.andrew.sap.services.comercial

enum class EstadoVinculoAdiantamento { NAO_INICIADO, CONCLUIDO, MISTO }

data class EstadoAdiantamentoAnterior(val contratoAtual: Int?, val devolvido: Boolean)

/** A mixed state requires manual investigation; never fill in missing writes after a timeout. */
fun estadoVinculoAdiantamento(
    contrato: Int,
    contratoNovo: Int?,
    anteriores: List<EstadoAdiantamentoAnterior>,
): EstadoVinculoAdiantamento {
    val novoLivre = contratoNovo == null
    val novoVinculado = contratoNovo == contrato
    val antigosOriginais = anteriores.all { it.contratoAtual == contrato && !it.devolvido }
    val antigosConcluidos = anteriores.all { it.contratoAtual == null && it.devolvido }
    return when {
        novoVinculado && antigosConcluidos -> EstadoVinculoAdiantamento.CONCLUIDO
        novoLivre && antigosOriginais -> EstadoVinculoAdiantamento.NAO_INICIADO
        else -> EstadoVinculoAdiantamento.MISTO
    }
}
