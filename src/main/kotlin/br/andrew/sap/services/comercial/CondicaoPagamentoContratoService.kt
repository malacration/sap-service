package br.andrew.sap.services.comercial

import br.andrew.sap.model.comercial.PrazoPagamentoDto
import br.andrew.sap.model.payment.PaymentTermsTypes
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.services.bank.PaymentTermsTypesService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.stock.ItemsService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Condicao de pagamento (OCTG.GroupNum) do contrato de venda futura.
 *
 * O contrato guarda a condicao do pedido que o originou (U_condicaoPagamento) porque o
 * desconto/juros financeiro de cada produto depende dela cruzada com a tabela de preco
 * (@CONDICOESFV, ver prazo-por-tabela-preco.sql). Sem isso a troca precificava os produtos
 * novos sem desconto nenhum.
 */
@Service
class CondicaoPagamentoContratoService(
    private val orderService: OrdersService,
    private val prazoPagamentoService: PrazoPagamentoService,
    private val itemService: ItemsService,
    private val paymentTermsTypesService: PaymentTermsTypesService,
) {

    private val logger = LoggerFactory.getLogger(javaClass)

    //mesma folga de centavo do arredondamento do front (Item.formula, toFixed(2))
    private val TOLERANCIA_PRECO = BigDecimal("0.01")

    /** Condicao do pedido que originou o contrato, para o contrato criado antes deste campo. So le: a troca grava junto com ela. */
    fun condicaoDoPedido(contrato: Contrato): Int {
        val pedido = orderService.getById(contrato.U_orderDocEntry).tryGetValue<OrderSales>()
        //-1 e condicao valida (a vista, ver Document.isAvista) - so nulo e ausencia de condicao
        return pedido.paymentGroupCode
            ?: throw Exception("O pedido original ${pedido.docNum ?: contrato.U_orderDocEntry} do contrato ${contrato.DocEntry} " +
                "não possui condição de pagamento - não há como definir o desconto da troca")
    }

    /**
     * Nome da condicao para exibir na tela. Best effort, como o cabecalho do contrato: falha na
     * busca nunca derruba a abertura do contrato - a tela mostra so o codigo.
     */
    fun preencheNome(contrato: Contrato): Contrato {
        contrato.CondicaoPagamentoNome = nome(contrato.U_condicaoPagamento ?: return contrato)
        return contrato
    }

    fun nome(condicao: Int): String? {
        //-1 e a condicao a vista do SAP, que pode nao ter cadastro em PaymentTermsTypes
        if(condicao == A_VISTA)
            return NOME_A_VISTA
        return try {
            paymentTermsTypesService.getById(condicao).tryGetValue<PaymentTermsTypes>().PaymentTermsGroupName
        } catch (e: Exception) {
            logger.warn("Nao foi possivel carregar o nome da condicao de pagamento [$condicao]", e)
            null
        }
    }

    /**
     * Confere que cada produto novo da troca foi precificado com a condicao do contrato:
     * preco da tabela x (1 - desconto) x (1 + juros) da condicao, x (1 - desconto do vendedor).
     * Mesma formula do front (Item.formula).
     *
     * Sem isso o back gravaria qualquer U_preco_negociado que chegasse - o desconto da condicao
     * so existiria se a tela lembrasse de aplicar.
     */
    fun validaPrecosDaTroca(contrato: Contrato, pedidoTroca: PedidoTroca) {
        val condicao = contrato.U_condicaoPagamento
            ?: throw Exception("O contrato ${contrato.DocEntry} não possui condição de pagamento. " +
                "Reabra a troca para atualizar o contrato com a condição do pedido original.")

        val prazosPorTabela = mutableMapOf<Int, List<PrazoPagamentoDto>>()
        pedidoTroca.itemRecebido.forEach { item ->
            val tabela = item.PriceList ?: throw Exception("IdTabela não pode ser nulo")
            val itemCode = item.ItemCode ?: throw Exception("A propriedade ItemCode não pode ser null")
            val prazo = prazosPorTabela
                .getOrPut(tabela) { prazoPagamentoService.getByTabelaParaContrato(tabela) }
                .firstOrNull { it.GroupNum == condicao.toString() }
                ?: throw Exception("A condição de pagamento $condicao do contrato não está disponível para a " +
                    "tabela de preço $tabela do produto $itemCode - escolha o produto em outra tabela")

            val esperado = precoComCondicao(itemService.getPriceBase(itemCode, tabela), prazo, item.DiscountPercent ?: 0.0)
            val enviado = BigDecimal((item.U_preco_negociado ?: 0.0).toString())
            if(esperado.subtract(enviado).abs() > TOLERANCIA_PRECO)
                throw Exception("Preço do produto $itemCode divergente da condição de pagamento do contrato " +
                    "(enviado: ${enviado.emReais()}, esperado: ${esperado.emReais()})")
        }
    }

    companion object {
        const val A_VISTA = -1
        const val NOME_A_VISTA = "À vista"

        /**
         * Nome para a listagem (odbc/contratos-lista.sql), que o traz do LEFT JOIN com OCTG. A condicao -1 nao tem linha la: sem isto o
         * contrato a vista aparecia sem rotulo. Nao consulta o SAP.
         */
        fun nomeNaLista(condicao: Int?, nome: String?): String? = nome ?: if (condicao == A_VISTA) NOME_A_VISTA else null

        fun precoComCondicao(precoTabela: Double, prazo: PrazoPagamentoDto, descontoVendedor: Double): BigDecimal {
            val cem = BigDecimal(100)
            return BigDecimal(precoTabela.toString())
                .multiply(BigDecimal.ONE.subtract(BigDecimal(prazo.U_desconto.toString()).divide(cem)))
                .multiply(BigDecimal.ONE.add(BigDecimal(prazo.U_juros.toString()).divide(cem)))
                .multiply(cem.subtract(BigDecimal(descontoVendedor.toString())).divide(cem))
                .setScale(2, RoundingMode.HALF_UP)
        }
    }
}
