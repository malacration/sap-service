package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.sap.documents.base.DocumentLines
import com.fasterxml.jackson.annotation.JsonIgnore
import java.math.BigDecimal

data class Bloqueio(val codigo: String, val mensagem: String)

data class LoteDisponivelDevolucao(
    val lote: String, val entregue: BigDecimal, val devolvido: BigDecimal, val disponivel: BigDecimal,
)

data class LinhaDisponivelDevolucao(
    val linha: Int, val item: String, val descricao: String?, val unidade: String?,
    val gerenciadoPorLote: Boolean, val entregue: BigDecimal, val devolvido: BigDecimal,
    val disponivel: BigDecimal, val precoUnitario: BigDecimal, val lotes: List<LoteDisponivelDevolucao>,
)

/**
 * Whole-line amounts of the invoice (for the full INV1 quantity), at the SAP amount precision.
 *
 * The optional fields let the preview repeat the SAP rounding instead of apportioning (635 of 635 partial returns and every
 * deduction of the 2026 returns in production match): [preco] = unit price after the line discount, when quantity x price
 * gives the invoice line; [deducao] and [deducaoFrete] = share of the merchandise and of the freight that the desonerado
 * ICMS takes off DocTotal. With them [tributos] is zero: the deduction explains all of it.
 */
data class ValorLinhaDevolucao(
    val linha: Int, val mercadoria: BigDecimal, val frete: BigDecimal, val tributos: BigDecimal,
    val preco: BigDecimal? = null, val deducao: BigDecimal? = null, val deducaoFrete: BigDecimal? = null,
)

/** Estimation inputs; server-side only. Null on the snapshot when they could not be read. */
data class BaseValoresDevolucao(
    val casas: Int, val freteNota: BigDecimal, val freteSemLinha: BigDecimal, val ajusteTributos: BigDecimal,
    val linhas: List<ValorLinhaDevolucao>,
)

data class ItensDevolucao(
    val contrato: Int, val nota: Int, val notaNum: String?, val versao: String,
    val linhas: List<LinhaDisponivelDevolucao>, val bloqueios: List<Bloqueio>,
    @get:JsonIgnore val valores: BaseValoresDevolucao? = null,
)

data class LotePedidoDevolucao(val lote: String, val quantidade: BigDecimal)
data class LinhaPedidoDevolucao(
    val linha: Int, val item: String, val quantidade: BigDecimal, val lotes: List<LotePedidoDevolucao>,
)
data class PreviaEsperada(
    val assinatura: String, val valorDevolucao: BigDecimal, val valorLiberado: BigDecimal,
)
data class PedidoDevolucaoEntrega(
    val chave: String, val linhas: List<LinhaPedidoDevolucao>, val previaEsperada: PreviaEsperada? = null,
)

/** Amounts of one selected line; [mercadoria] is what SAP will compute, or the LineTotal sent (SelecaoDevolucaoEntrega.fecharNota). */
data class LinhaValorada(
    val linha: Int, val quantidade: BigDecimal, val mercadoria: BigDecimal, val frete: BigDecimal, val tributos: BigDecimal,
    val base: ValorLinhaDevolucao,
)

data class SelecaoValidada(
    val linhasOrin: List<DocumentLines>, val valorMercadoria: BigDecimal, val valorFrete: BigDecimal,
    val valorDevolucaoEstimado: BigDecimal, val assinaturaSelecao: String, val bloqueios: List<Bloqueio>,
    val avisos: List<String> = emptyList(), val linhas: List<LinhaValorada> = emptyList(),
)

data class SelecaoPrevia(
    val valorMercadoria: BigDecimal, val valorFrete: BigDecimal, val valorDevolucao: BigDecimal,
    val estimado: Boolean = true,
)
data class DocumentoApropriacao(val docEntry: Int, val docNum: String?, val data: String?, val valor: BigDecimal)
data class AdiantamentoApropriacao(val docEntry: Int, val docNum: String?, val valorSacado: BigDecimal)
data class ExtraApropriacao(val tipo: String, val transId: Int, val valor: BigDecimal)
data class PreviaApropriacao(
    val situacao: String, val documento: DocumentoApropriacao?, val adiantamentos: List<AdiantamentoApropriacao>,
    val extras: List<ExtraApropriacao>, val valorLiberado: BigDecimal, val valorReapropriado: BigDecimal,
    val valorDisponivelOutrasNotas: BigDecimal, val dataLancamentoCancelamento: String,
)
/**
 * [utilizacao] and [cfop] are what SAP derives from the invoice line: shown in the preview, never sent.
 * The other fields are sent in the ORIN line because SAP does not copy them.
 */
data class LinhaFiscalDevolucao(
    val linha: Int, val utilizacao: Int?, val cfop: String?,
    val precoNegociado: BigDecimal? = null, val precoBase: BigDecimal? = null, val deposito: String? = null,
    val despesas: List<DespesaLinhaDevolucao> = emptyList(),
)
/** Line freight (INV2) returned by this ORIN line; [grupo] = INV2.GroupNum it is linked to. */
data class DespesaLinhaDevolucao(val codigo: Int, val grupo: Int, val valor: BigDecimal)
/** Freight returned by this ORIN; [linha] = INV3 line it is linked to. */
data class FreteFiscalDevolucao(val codigo: Int, val linha: Int, val valor: BigDecimal, val negociado: BigDecimal?)
/** [sequencia], [serie] and [modelo] are the SAP defaults: checked and shown, never sent. */
data class ParametrosFiscais(
    val status: String, val sequencia: Int? = null, val serie: Int? = null, val modelo: String? = null,
    val linhas: List<LinhaFiscalDevolucao> = emptyList(), val bloqueios: List<Bloqueio> = emptyList(),
    val naturezaOperacao: String? = null, val notaReferenciada: Int? = null,
    val frete: FreteFiscalDevolucao? = null, val anexo: Int? = null,
)
data class PreviaDevolucaoEntrega(
    val contrato: Int, val nota: Int, val notaNum: String?, val cliente: String, val clienteNome: String?,
    val filial: String, val totalNota: BigDecimal, val linhas: List<LinhaDisponivelDevolucao>,
    val selecao: SelecaoPrevia?, val apropriacao: PreviaApropriacao, val fiscal: ParametrosFiscais,
    val bloqueios: List<Bloqueio>, val avisos: List<String>, val assinatura: String,
)
