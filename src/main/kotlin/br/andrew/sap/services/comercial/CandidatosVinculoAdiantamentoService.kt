package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.math.BigDecimal

data class SnapshotCandidatoVinculo(
    val docEntry: Int, val docNum: Int, val data: String, val cliente: String, val filial: Int,
    val total: BigDecimal, val pagoCabecalho: BigDecimal, val pago: BigDecimal,
    val cancelado: Boolean, val aberto: Boolean, val contaControle: String,
    val contratoAtual: Int?, val devolvido: Boolean, val apropriado: BigDecimal,
    val parcelas: Int, val naoQuitadas: Int, val parcelasInvalidas: Int, val pagoParcelas: BigDecimal,
    val conciliacoes: Int, val outrasConciliacoes: Int, val outroPedidoAberto: Boolean,
    val transId: Int? = null, val lancamentoExiste: Boolean = false, val contaCliente: String = "",
) {
    /** Same paid rule as [avaliarCandidatoVinculo]; feeds the DownPaymentType fallback evidence. */
    fun quitado(): Boolean = pago >= total - BigDecimal("0.01") && parcelas > 0 && naoQuitadas == 0 && parcelasInvalidas == 0

    fun evidenciaFatura(): EvidenciaFaturaAdiantamento = EvidenciaFaturaAdiantamento(transId, lancamentoExiste, quitado())

    fun candidato(tipoEhFatura: Boolean): CandidatoVinculo = CandidatoVinculo(
        docEntry, cliente, filial, tipoEhFatura, cancelado, devolvido, total, pago,
        parcelas > 0 && naoQuitadas == 0 && parcelasInvalidas == 0, apropriado, outrasConciliacoes > 0,
        contratoAtual, outroPedidoAberto, contaControle, contaCliente)
}

@Service
class CandidatosVinculoAdiantamentoService(private val odbc: OdbcClient) {
    fun consultar(contrato: Int): List<SnapshotCandidatoVinculo> =
        odbc.consultar(SqlResource.carregar("odbc/vinculo-adiantamentos-candidatos.sql"), mapOf("contrato" to contrato), 5000)
            .rows.map(::snapshotCandidato)
}

internal fun snapshotCandidato(row: Map<String, Any?>): SnapshotCandidatoVinculo {
    fun texto(nome: String): String = row[nome]?.toString() ?: error("Campo $nome ausente na consulta de adiantamentos")
    fun numero(nome: String): BigDecimal = texto(nome).toBigDecimal()
    fun inteiro(nome: String): Int = numero(nome).intValueExact()
    fun opcionalInteiro(nome: String): Int? = row[nome]?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.toBigDecimal()?.intValueExact()
    check(inteiro("PagamentosInvalidos") == 0) { "Pagamento sem valor na consulta de adiantamentos" }
    check(inteiro("ApropriacoesInvalidas") == 0) { "Apropriação sem valor na consulta de adiantamentos" }
    val tipoPedido = opcionalInteiro("U_TX_DocTypeRef")
    val pedido = opcionalInteiro("U_TX_DocEntryRef")
    val pedidoContrato = inteiro("PedidoContrato")
    val outroPedido = tipoPedido == 17 && (pedido == null || pedido != pedidoContrato)
    // An unknown referenced order cannot be treated as closed.
    val pedidoFechado = pedido != null && row["PedidoStatus"]?.toString() == "C" &&
        row["PedidoCancelado"]?.toString() in setOf("N", "Y", "C")
    val outroPedidoAberto = outroPedido && !pedidoFechado
    val cancelado = when (texto("CANCELED")) { "N" -> false; "Y", "C" -> true; else -> error("Situação de cancelamento inválida") }
    val aberto = when (texto("DocStatus")) { "O" -> true; "C" -> false; else -> error("Situação de adiantamento inválida") }
    return SnapshotCandidatoVinculo(
        inteiro("DocEntry"), inteiro("DocNum"), texto("DocDate"), texto("CardCode"), inteiro("BPLId"),
        numero("DocTotal"), numero("PaidToDate"), numero("Pago"), cancelado, aberto,
        row["CtlAccount"]?.toString().orEmpty(), opcionalInteiro("U_venda_futura"), inteiro("Devolvido") != 0,
        numero("Apropriado"), inteiro("Parcelas"), inteiro("NaoQuitadas"), inteiro("ParcelasInvalidas"), numero("PagoParcelas"),
        inteiro("Conciliacoes"), inteiro("OutrasConciliacoes"), outroPedidoAberto,
        opcionalInteiro("TransId"), row["LancamentoExiste"]?.toString()?.trim()?.toBigDecimal()?.intValueExact() == 1,
        row["ContaCliente"]?.toString().orEmpty())
}
