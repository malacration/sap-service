package br.andrew.sap.model.self.vendafutura

import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.stock.ItemsService
import br.andrew.sap.services.batch.BatchId
import br.andrew.sap.services.pricing.ComissaoService
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date


@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class Contrato(
    val U_orderDocEntry : Int,
    val U_cardCode : String,
    @JsonProperty("AR_CF_LINHACollection")
    val itens : MutableList<Item>,
    val U_vendedor : Int,
    val U_cardName : String,
    val U_filial  : Int,
    //var, nao val: a troca ajusta o frete pela quantidade liquida (ver TrocaContratoService)
    var U_valorFrete  : Double = 0.0,
    dataCriacao : Date = Date()
): BatchId {

    /**
     * Localidade de entrega negociada. Unica entrada de calculo de frete guardada no contrato -
     * a regiao e as faixas sao sempre relidas do cadastro vigente da filial, entao editar a
     * tabela de frete nao muda contrato nenhum sozinho.
     *
     * Nulo em contrato criado antes desta funcionalidade: a retirada segue normal (ela confia no
     * U_valorFrete ja atribuido), e a troca resolve pelo pedido original se o contrato tem frete.
     */
    @JsonProperty("U_Localidade")
    var U_Localidade : Int? = null

    /** Regiao que valia na assinatura. Historico - nunca entra em calculo. */
    @JsonProperty("U_RegiaoCode")
    var U_RegiaoCode : String? = null

    /**
     * Condicao de pagamento (OCTG.GroupNum) do pedido original. Define o desconto/juros
     * financeiro dos produtos novos na troca (ver CondicaoPagamentoContratoService).
     *
     * Nulo em contrato criado antes deste campo: preenchido sob demanda ao abrir a troca
     * (POST /contrato-venda-futura/{docEntry}/condicao-pagamento/sanitizar).
     */
    @JsonProperty("U_condicaoPagamento")
    var U_condicaoPagamento : Int? = null

    @JsonProperty("U_status")
    var U_status : Status = Status.aberto

    /**
     * ENTREGA, RETIRADA ou INDEFINIDO (TipoFrete), a partir do Incoterms do pedido de origem.
     * Nulo em contrato anterior ao campo: a troca resolve pelo pedido e grava no PUT dela.
     */
    @JsonProperty("U_tipoFrete")
    @get:JsonInclude(value = JsonInclude.Include.CUSTOM, valueFilter = OmiteTipoFrete::class) //so vai ao SAP depois de confirmado (CamposNovosVendaFutura)
    var U_tipoFrete : String? = null

    @JsonProperty("U_valorProdutos")
    var U_valorProdutos : Double = 0.0
        get() {
            return if(itens.size == 0)
                field
            else
                totalProdutos().toDouble()
        }
        set(value) {
            field = value
        }

    fun total(): BigDecimal {
        return totalProdutos()
            .plus(BigDecimal(U_valorFrete.toString()))
            .setScale(2, RoundingMode.HALF_DOWN)
    }

    /**
     * Troca produtos ainda nao retirados por outros e devolve a diferenca de valor dos PRODUTOS.
     *
     * O frete nao e tocado aqui: ele e ajustado pela quantidade liquida da troca em
     * TrocaContratoService (remocao pelo frete residual por unidade, adicao pela tabela vigente ou
     * por valor liberado). A troca nunca recalcula o frete do contrato inteiro.
     *
     * Quantidade ja entregue e validada antes (TrocaContratoService); aqui so o limite contratado.
     */
    fun troca(pedidoTroca: PedidoTroca, itemService: ItemsService, comissaoService: ComissaoService): BigDecimal {
        val valorOriginal = totalProdutos()
        pedidoTroca.itemSaida.groupBy { it.itemCode }.forEach { (itemCode, saidas) ->
            var restante = saidas.sumOf { it.quantidade }
            val linhas = itens.filter { it.U_itemCode == itemCode }
            if (linhas.sumOf { it.U_quantity } + 0.0001 < restante)
                throw Exception("Nao e possivel trocar uma quantidade superior ao contrato")
            linhas.forEach { linha ->
                if (restante <= 0.0) return@forEach
                val retirar = minOf(linha.U_quantity, restante)
                linha.U_quantity -= retirar
                restante -= retirar
            }
            itens.removeIf { it.U_itemCode == itemCode && it.U_quantity <= 0.0001 }
        }

        val tableaEx = Exception("IdTabela nao pode ser nulo")
        pedidoTroca.itemRecebido.forEach { item ->
            itens.add(ContratoParse.parse(
                item.aplicaBase(0.0,item.PriceList ?: throw tableaEx,comissaoService.getByIdTabela(item.PriceList!!))
                    .atualizaPrecoBase(itemService).also {
                        it.DiscountPercent = item.DiscountPercent ?: 0.0
                    }
            ))
        }
        return totalProdutos().minus(valorOriginal)
    }

    /** Base do frete: a formula da regiao multiplica pela quantidade de itens, nao pelo valor. */
    fun quantidadeTotal(): Double {
        return itens.sumOf { it.U_quantity }
    }

    var DocNum : Int? = null
    var DocEntry : Int? = null
    var Series : String? = null
    var U_dataCriacao : String = SimpleDateFormat("yyyy-MM-dd").format(dataCriacao)

    var SalesEmployeeName: String? = null
    var OrderDocNum: String? = null
    var Bplname: String? = null
    //so exibicao, como Bplname: preenchido no GET do contrato, nunca vai no PUT (nulo = omitido)
    @JsonProperty("CondicaoPagamentoNome")
    var CondicaoPagamentoNome: String? = null
    var TotalProdutosCalculado : Double? = null

    // Rastreio (CarimboPortal / RastreioContratoConfiguration): quem criou e quem alterou por ultimo pelo
    // portal. Ficam no model porque a troca grava o contrato com PUT, que zera o campo omitido: sem eles o
    // criador se perderia. O valor so vem do SAP (o contrato nunca e recebido do navegador) e o CarimboPortal
    // sobrescreve o alterado_* em toda gravacao. O usuario pode ser o CPF: sai das respostas (semUsuarioPortal).
    @JsonProperty("U_portal_criado_por") var U_portal_criado_por : String? = null
    @JsonProperty("U_portal_criado_sap") var U_portal_criado_sap : String? = null
    @JsonProperty("U_portal_criado_email") var U_portal_criado_email : String? = null
    @JsonProperty("U_portal_criado_em") var U_portal_criado_em : String? = null
    @JsonProperty("U_portal_alterado_por") var U_portal_alterado_por : String? = null
    @JsonProperty("U_portal_alterado_sap") var U_portal_alterado_sap : String? = null
    @JsonProperty("U_portal_alterado_email") var U_portal_alterado_email : String? = null
    @JsonProperty("U_portal_alterado_em") var U_portal_alterado_em : String? = null

    /** Para responder ao navegador: tira o usuario do portal (login, as vezes o CPF). Nao grave depois disso. */
    fun semUsuarioPortal(): Contrato {
        U_portal_criado_por = null
        U_portal_alterado_por = null
        return this
    }

    override fun getId(): String {
        return this.DocEntry.toString()
    }

    fun totalProdutos(): BigDecimal {
        return itens.map{ it.total() }.sumOf { it }
    }

    fun tudoEntregue(entregas: List<Document>): Boolean {
        val entregue: Map<String, Double> = entregas.asSequence()
            .filter { it.Cancelled == Cancelled.tNO }
            .flatMap { e ->
                val sign = if (e.docObjectCode == DocumentTypes.oCreditNotes) -1.0 else 1.0
                e.DocumentLines.asSequence().map { it.ItemCode to ((it.Quantity ?: "0").replace(',', '.').toDoubleOrNull() ?: 0.0) * sign }
            }
            .groupBy { it.first ?: throw Exception("Nao e permitido item sem ItemCode") }
            .mapValues { (_, xs) -> xs.sumOf { it.second } }

        val contratado: Map<String, Double> = this.itens
            .groupBy { it.U_itemCode }
            .mapValues { (_, xs) -> xs.sumOf { it.U_quantity } }

        // Conclui somente quando cada item foi entregue exatamente na quantidade contratada.
        // Entrega a mais que o contrato (ou item fora do contrato) reprova a conclusao.
        return (contratado.keys + entregue.keys).all { itemCode ->
            Math.abs((entregue[itemCode] ?: 0.0) - (contratado[itemCode] ?: 0.0)) < 0.0001
        }
    }

    /**
     * Status para o qual o contrato deve voltar quando uma devolucao ou um cancelamento de nota
     * desfaz parte das entregas depois de ele ja estar entregue/concluido. Nulo = nada a regredir.
     *
     * Volta para aberto, e nao para entregue: se a mercadoria nao esta toda entregue, falta retirada,
     * e e o aberto que libera retirar de novo. Quando a retirada acontecer, o ConcluiContratosSchedule
     * leva o contrato adiante pelo caminho normal. Cancelado nunca reabre.
     *
     * Caso real: contrato 585 concluido em 07/10 com 12 sacas entregues; em 15/10 a devolucao de 2
     * sacas deixou 10 entregues e o contrato continuou concluido.
     */
    fun statusRegredido(entregas: List<Document>): Status? {
        if (U_status != Status.entregue && U_status != Status.concluido)
            return null
        return if (tudoEntregue(entregas)) null else Status.aberto
    }

    companion object{
        @JsonIgnoreProperties
        fun getAllProperties(): List<String> {
            return listOf(
                "U_orderDocEntry",
                "U_cardCode",
                "U_vendedor",
                "U_cardName",
                "U_filial",
                "U_valorFrete",
                "U_Localidade",
                "U_RegiaoCode",
                "U_condicaoPagamento",
                "U_status",
                "U_tipoFrete",
                "DocNum",
                "DocEntry",
                "Series",
                "U_dataCriacao",
            )
        }
    }
}
