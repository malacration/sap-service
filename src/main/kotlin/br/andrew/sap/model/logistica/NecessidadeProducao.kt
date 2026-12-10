package br.andrew.sap.model.logistica

import com.fasterxml.jackson.annotation.JsonIgnore
import java.math.BigDecimal

/** Deposito que a tela oferece no filtro, ja agrupavel pela filial. */
data class DepositoNecessidade(
    val whsCode: String,
    val whsName: String,
    val filial: Int,
    val filialNome: String?,
    val estoque: BigDecimal,
)

/**
 * Uma linha da necessidade de producao. Todas as quantidades na unidade de estoque do item.
 *
 * semPrevisao = o que falta entregar das notas de simples faturamento; o saldo de contrato de venda
 * futura e a coluna propria contratoVendaFutura. emProducao = ordens planejadas e liberadas;
 * emCarregamento = pedido + nota de venda futura em ordem de carregamento Aberta (ja contados em
 * pedido e semPrevisao: e uma fatia deles, nao se soma).
 */
data class NecessidadeProducaoLinha(
    val itemCode: String,
    val itemName: String,
    val grupo: String?,
    /** U_linha_sustennutri: codigo da linha de produto (premium, mega...); a tela agrupa por ela. */
    val linha: String?,
    /** Descricao do valor valido (OX PREMIUM); nulo se o codigo nao estiver cadastrado. */
    val linhaNome: String?,
    /** Posicao do valor valido no SAP, para ordenar os grupos. */
    val linhaOrdem: Int?,
    val unidade: String?,
    val estoque: BigDecimal,
    val pedido: BigDecimal,
    val contratoVendaFutura: BigDecimal,
    val semPrevisao: BigDecimal,
    val emProducao: BigDecimal,
    val emCarregamento: BigDecimal,
) {
    /** Ordenacao padrao da tela (o menor primeiro e o que mais falta); fora do JSON. */
    @get:JsonIgnore
    val saldoParaPedido: BigDecimal get() = estoque - pedido
}

data class NecessidadeProducao(
    val linhas: List<NecessidadeProducaoLinha>,
    /** Depositos em que o estoque foi somado - os marcados menos os excluidos por configuracao. */
    val depositos: List<String>,
    /** Filiais em que a venda (pedido e sem previsao) foi somada. */
    val filiais: List<Int>,
    /** Configuracao vigente, para a tela explicar o recorte. */
    val depositosExcluidos: List<String>,
    val utilizacoesSimplesFaturamento: List<Int>,
)

/** O que se abre ao clicar numa coluna. */
enum class DetalheNecessidade { PEDIDO, CONTRATO, SEM_PREVISAO, EM_PRODUCAO, EM_CARREGAMENTO }

/** Origem de um documento do detalhe. */
enum class TipoDocumentoNecessidade { PEDIDO, VENDA_FUTURA, SIMPLES_FATURAMENTO, ORDEM_PRODUCAO }

/**
 * Um documento por tras de uma celula da necessidade de producao, na unidade de estoque.
 *
 * quantidade e o total do documento para o item; entregue ja desconta a devolucao (venda futura);
 * emPedido so existe no contrato (retirada ja pedida); saldo e o que entra na celula.
 */
data class DocumentoNecessidade(
    val tipo: TipoDocumentoNecessidade,
    val docEntry: Int,
    val docNum: Int,
    val data: String?,
    val previsao: String?,
    val cardCode: String?,
    val cardName: String?,
    val filial: Int,
    val filialNome: String?,
    val deposito: String?,
    val vendedor: String?,
    val contratoVendaFutura: Int?,
    /** DocEntry da ordem de carregamento (so no detalhe de Em carregamento). */
    val ordemCarregamento: Int? = null,
    val quantidade: BigDecimal,
    val entregue: BigDecimal,
    val emPedido: BigDecimal,
    val saldo: BigDecimal,
)

data class NecessidadeProducaoDetalhe(
    val itemCode: String,
    val detalhe: DetalheNecessidade,
    val documentos: List<DocumentoNecessidade>,
    /** Filiais em que a venda foi somada. */
    val filiais: List<Int>,
) {
    val total: BigDecimal get() = documentos.fold(BigDecimal.ZERO) { soma, it -> soma + it.saldo }
}
