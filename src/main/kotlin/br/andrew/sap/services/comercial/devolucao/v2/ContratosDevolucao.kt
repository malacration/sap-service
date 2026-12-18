package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.sap.documents.base.DocumentLines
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

data class ItensDevolucao(
    val contrato: Int, val nota: Int, val notaNum: String?, val versao: String,
    val linhas: List<LinhaDisponivelDevolucao>, val bloqueios: List<Bloqueio>,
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

data class SelecaoValidada(
    val linhasOrin: List<DocumentLines>, val valorMercadoria: BigDecimal, val valorFrete: BigDecimal,
    val valorDevolucaoEstimado: BigDecimal, val assinaturaSelecao: String, val bloqueios: List<Bloqueio>,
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
data class LinhaFiscalDevolucao(val linha: Int, val utilizacao: Int?, val cfop: String?)
data class ParametrosFiscais(
    val status: String, val sequencia: Int? = null, val serie: Int? = null, val modelo: String? = null,
    val linhas: List<LinhaFiscalDevolucao> = emptyList(), val bloqueios: List<Bloqueio> = emptyList(),
)
data class PreviaDevolucaoEntrega(
    val contrato: Int, val nota: Int, val notaNum: String?, val cliente: String, val clienteNome: String?,
    val filial: String, val totalNota: BigDecimal, val linhas: List<LinhaDisponivelDevolucao>,
    val selecao: SelecaoPrevia?, val apropriacao: PreviaApropriacao, val fiscal: ParametrosFiscais,
    val bloqueios: List<Bloqueio>, val avisos: List<String>, val assinatura: String,
)
