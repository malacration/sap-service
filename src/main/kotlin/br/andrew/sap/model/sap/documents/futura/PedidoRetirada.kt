package br.andrew.sap.model.sap.documents.futura

import br.andrew.sap.infrastructure.takeSemCortarSurrogate
import br.andrew.sap.services.comercial.troca.FreteResidualContrato

import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.Quotation
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import java.math.BigDecimal
import java.math.RoundingMode

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class PedidoRetirada(
    val docEntryVendaFutura : Int,
    val itensRetirada : List<ItemRetirada>,
    //Endereco de entrega escolhido na tela. Nulo: contrato com localidade usa o bo_ShipTo dela, ou o
    //primeiro, como a tela; contrato antigo, sem localidade, deixa o SAP aplicar o endereco padrao.
    val shipToCode : String? = null,
    //Chave gerada pela tela a cada pedido novo: repetida, devolve a mesma cotacao (RetiradaComChave).
    val chave : String? = null){

    fun parse(
        contrato: Contrato,
        usage: Int,
        docDueDate : String? = null,
        order : Document,
        numerosBoletos: List<String> = listOf(),
        entregasFaturadas : List<Document> = listOf(),
        //Endereco que a validacao de regiao resolveu e aprovou. Vai no shipToCode para o SAP
        //entregar exatamente onde foi validado: sem ele, cliente antigo que nao manda endereco
        //deixava o SAP aplicar o padrao DELE, que nao e necessariamente o que foi conferido.
        enderecoValidado : String? = null
    ): Quotation {
        val itemOriginal = order.DocumentLines?.get(0)
        return Quotation(
            CardCode = contrato.U_cardCode,
            DocDueDate = docDueDate,
            DocumentLines = contrato.itens.filter { base ->
                itensRetirada.any{
                    it.itemCode == base.U_itemCode && it.LineId == base.LineId
                }
            }.map { parse(it,usage,itemOriginal) },
            BPL_IDAssignedToInvoice = contrato.U_filial.toString()
        ).also {
            it.salesPersonCode = contrato.U_vendedor
            it.U_venda_futura = contrato.DocEntry
            it.Incoterms = order.TaxExtension?.Incoterms
            it.U_entrega_vf = 1
            it.paymentGroupCode = -1
            it.journalMemo = "Entrega de mercadoria ref a contrato Nº ${contrato.DocEntry}"
            it.comments = observacaoComPedido(it.journalMemo!!, order.comments)
            it.ClosingRemarks = observacaoFooter(contrato, numerosBoletos)
            it.shipToCode = enderecoValidado ?: shipToCode
            it.frete = freteResidual(contrato, it.quantidadeProdutos(), entregasFaturadas)
        }
    }

    /**
     * Frete da retirada rateado sobre o SALDO do contrato, nao sobre o contrato inteiro:
     *
     *     frete = (valorFrete do contrato - frete ja faturado) * QUANTIDADE da retirada
     *             / (quantidade do contrato - quantidade ja faturada)
     *
     * A base e QUANTIDADE DE ITENS, nao valor: o frete e calculado multiplicando pela quantidade
     * (ver Regiao.calcularFrete), entao retirar 1 item de 100 leva 1% do frete, independente de
     * aquele item ser o mais caro ou o mais barato do contrato.
     *
     * Isso faz a retirada absorver o desvio das notas anteriores - se uma nota saiu com frete a
     * maior ou a menor, o residual encolhe/aumenta e as proximas se ajustam sozinhas. Na ultima
     * retirada a base da retirada iguala a base residual, entao o frete dela e exatamente o
     * residual e o somatorio do contrato sempre fecha no valorFrete contratado.
     *
     * Multiplica antes de dividir e arredonda uma unica vez no fim, na mesma ordem de operacoes
     * da SBO_SP_VALIDACAO_VENDA_FUTURA, que revalida esse valor no faturamento. Dividir primeiro
     * nao serve: divide(divisor, RoundingMode) devolve o resultado na escala do dividendo (2
     * casas, vindo do setScale de totalProdutos), o que arredondava a proporcao e errava o frete
     * em ate 0,5% do valor do contrato.
     *
     * Residual nao positivo (contrato ja cobrou todo o frete, ou cobrou a maior) devolve null:
     * a nota sai sem despesa de frete e nada trava - nao se lanca despesa adicional negativa.
     *
     * Devolucao que estorna adiantamento (linha com base 203) fica de fora: a linha do adiantamento
     * tem quantidade = valor e preco 1, e somada como "itens devolvidos" inflava a base residual e
     * zerava o frete (contrato 699). A SBO_SP_VALIDACAO_VENDA_FUTURA aplica o mesmo filtro.
     */
    fun freteResidual(contrato: Contrato, quantidadeRetirada: BigDecimal, entregasFaturadas: List<Document>): Double? {
        if(contrato.U_valorFrete <= 0)
            return null
        // Mesma base que a troca usa para abater frete (FreteResidualContrato). Devolucao de
        // adiantamento (base 203) fica de fora la, por documento, como na SBO_SP_VALIDACAO_VENDA_FUTURA.
        return FreteResidualContrato.saldo(contrato.U_valorFrete, contrato.quantidadeTotal(), entregasFaturadas)
            .freteDe(quantidadeRetirada)
            ?.toDouble()
    }

    fun parse(itemContrato: Item, usage :Int, lineOriginal : DocumentLines?): DocumentLines {
        return Product(
            itemCode = itemContrato.U_itemCode,
            quantity = (itensRetirada
                .filter { it.itemCode == itemContrato.U_itemCode && it.LineId == itemContrato.LineId }
                .firstOrNull()?: throw Exception("Parse de item nao encontrado")
            ).quantidade.toString() ,
            unitPrice = itemContrato.U_precoNegociado.toString(),
            usage
        ).also {
            it.U_preco_negociado = itemContrato.U_precoNegociado
            it.MeasureUnit = itemContrato.U_MeasureUnit
            it.CommisionPercent = itemContrato.U_comissao
            it.DiscountPercent = 0.0
            it.U_preco_base = itemContrato.U_precoBase
            it.U_idTabela = lineOriginal?.U_idTabela
            it.CostingCode = lineOriginal?.CostingCode
            it.CostingCode2 = lineOriginal?.CostingCode2
            it.LineTotal = null
        }
    }

    /**
     * Comments da retirada: a referencia ao contrato e, depois, a observacao do pedido original (o campo
     * "Observacao" da tela de pedido, que grava em Comments). Segue da cotacao para o pedido e a nota.
     * Comments tem 254 caracteres no SAP B1: se nao couber, corta a observacao do pedido, nunca a
     * referencia ao contrato. Pedido sem observacao mantem so a referencia.
     */
    fun observacaoComPedido(referencia: String, observacaoPedido: String?): String {
        val separador = " - "
        val espaco = LIMITE_COMMENTS - referencia.length - separador.length
        val observacao = observacaoPedido?.trim()?.takeIf { it.isNotEmpty() }
        if (observacao == null || espaco <= 0)
            return referencia.take(LIMITE_COMMENTS)
        val cortada = observacao.takeSemCortarSurrogate(espaco)
        return "$referencia$separador${cortada.trimEnd()}"
    }

    /**
     * Sem numero de boleto - retirada lancada antes de os boletos existirem, ou BankPlus fora - a
     * observacao cita so o contrato. Ela segue da cotacao para o pedido e a nota, e "nao encontrados"
     * ficava impresso na nota mesmo depois de os boletos serem emitidos.
     */
    fun observacaoFooter(contrato: Contrato, numerosBoletos: List<String>): String {
        val boletos = numerosBoletos
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
        val base = "Faturamento referente a entrega de mercadorias do contrato Nº ${contrato.DocEntry}"
        return if (boletos.isBlank()) "$base, com referencia aos boletos do contrato."
            else "$base com referencia aos boletos numero $boletos."
    }

    companion object {
        /** Tamanho de Comments (OQUT/ORDR/OINV) no SAP B1. */
        const val LIMITE_COMMENTS = 254
    }
}


@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class ItemRetirada(
    val itemCode: String,
    val quantidade: Double,
    val LineId : Int){
}
