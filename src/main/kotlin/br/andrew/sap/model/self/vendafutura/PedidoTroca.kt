package br.andrew.sap.model.self.vendafutura

import br.andrew.sap.model.forca.Produto
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.Product
import java.math.BigDecimal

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
    /**
     * O que o vendedor viu na previa e confirmou. Obrigatoria na gravacao: dentro da trava a troca
     * e recalculada e recusada (409) se divergir. A previa ignora.
     */
    val previaEsperada : PreviaEsperada? = null,
)

/** Impressao digital da previa (PreviaTroca.assinatura + os dois valores que o vendedor ve). */
class PreviaEsperada(
    val diferencaTotal : BigDecimal,
    val freteNovo : BigDecimal,
    val assinatura : String,
)

class ItemTroca(
    val itemCode : String,
    val quantidade : Double,
    val precoNegociado : Double,
    /** Linha do contrato que o vendedor escolheu (o mesmo item pode estar em linhas de precos diferentes). */
    @com.fasterxml.jackson.annotation.JsonProperty("LineId")
    val LineId : Int? = null,
)