package br.andrew.sap.services.comercial

enum class EstadoVinculoAdiantamento { NAO_INICIADO, CONCLUIDO, MISTO }

data class EstadoAdiantamentoAnterior(val docEntry: Int, val contratoAtual: Int?, val devolvido: Boolean)

/** A mixed state requires manual investigation; never fill in missing writes after a timeout.
 * Callers must normalize SAP's null/empty contract UDF to null and reject malformed values.
 */
fun estadoVinculoAdiantamento(
    contrato: Int,
    contratoNovo: Int?,
    selecionados: Set<Int>,
    anteriores: List<EstadoAdiantamentoAnterior>,
): EstadoVinculoAdiantamento {
    if (anteriores.size != selecionados.size || anteriores.map { it.docEntry }.toSet() != selecionados)
        return EstadoVinculoAdiantamento.MISTO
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
