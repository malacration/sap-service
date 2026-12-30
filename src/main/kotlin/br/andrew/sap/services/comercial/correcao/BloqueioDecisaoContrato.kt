package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.services.comercial.SituacaoRecusadaException
import org.springframework.stereotype.Component

/**
 * Retirada e troca de todo contrato que espera a decisao de uma pessoa ([CatalogoCorrecoes.excluidos]): movimentar antes muda o
 * que ela vai decidir. No 717, por exemplo, a NF 76129 voltou inteira e a NF 76222 pode ser a entrega que a substituiu; ate
 * decidirem, o saldo mostra como livre o que talvez ja tenha saido. Contrato so com correcoes a aplicar nao e bloqueado.
 *
 * Libera quando um admin registra a decisao ([DecisaoContratoService]). Sem conseguir ler o historico, lanca: nada e liberado.
 */
@Component
class BloqueioDecisaoContrato(private val catalogo: CatalogoCorrecoes, private val decisoes: DecisaoContratoService) {
    /** Nulo = pode movimentar. So o contrato da lista custa uma consulta. */
    fun motivo(contrato: Int): String? =
        if (catalogo.excluidos.any { it.contrato == contrato } && contrato !in decisoes.decididos(listOf(contrato))) MENSAGEM
        else null

    fun exigirLiberado(contrato: Int) {
        motivo(contrato)?.let { throw SituacaoRecusadaException(it) }
    }

    companion object {
        const val MENSAGEM = "Contrato aguardando decisão sobre a devolução; procure o financeiro"
    }
}
