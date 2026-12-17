package br.andrew.sap.model.self.vendafutura

import br.andrew.sap.model.forca.Produto
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.Product

/**
 * Troca do contrato: so remover (itemRecebido vazio), so incluir (itemSaida vazio) ou os dois.
 * Os dois vazios e erro (TrocaContratoService).
 */
class PedidoTroca(
    val docEntry : String,
    val itemSaida : List<ItemTroca> = listOf(),
    val itemRecebido : List<Product> = listOf(),
    /** Nonces de liberacao (POST /contrato-venda-futura/{docEntry}/liberacao) que esta troca usa. */
    val liberacoes : List<String>? = null,
    /** Frete por unidade digitado para a quantidade adicionada. Exige a liberacao FRETE_TROCA. */
    val freteManualPorUnidade : Double? = null,
)

class ItemTroca(
    val itemCode : String,
    val quantidade : Double,
    val precoNegociado : Double
)