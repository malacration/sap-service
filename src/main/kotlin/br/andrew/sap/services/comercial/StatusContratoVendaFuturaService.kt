package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.model.authentication.IdentidadePortal
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal

data class ItemRevisaoStatus(val item: String, val contratado: BigDecimal, val entregue: BigDecimal)
data class ContratoRevisaoStatus(
    val contrato: Int, val docNum: Int?, val cliente: String?, val nomeCliente: String?, val filial: Int?,
    val status: String, val itens: List<ItemRevisaoStatus>,
)
data class ResultadoRevisaoStatus(val contrato: Int, val status: String, val mensagem: String)

/**
 * Status do contrato a partir das entregas: quem reabre o contrato entregue/concluido cuja devolucao
 * ou nota cancelada desfez parte das entregas (Contrato.statusRegredido). Usado pelo
 * ConcluiContratosSchedule, pela devolucao de entrega do portal e pela tela de sanitizacao, que
 * revisa os casos antigos que o schedule nao pega (janela de 30 dias).
 */
@Service
class StatusContratoVendaFuturaService(
    private val contratos: ContratoVendaFuturaService,
    private val invoiceService: InvoiceService,
    private val creditNotesService: CreditNotesService,
    private val impostosDesonerados: ImpostosDesonerados,
    private val odbc: OdbcClient,
) {
    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    private val logger = LoggerFactory.getLogger(StatusContratoVendaFuturaService::class.java)
    private val sqlRevisao by lazy { SqlResource.carregar("odbc/contratos-status-revisao.sql") }

    fun entregas(idContrato: Int): List<Document> {
        val filter = Filter(
            Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL),
            Predicate("U_venda_futura", idContrato, Condicao.EQUAL),
            Predicate("DownPaymentAmountSC", 0, Condicao.EQUAL))
        return listOf(creditNotesService, invoiceService)
            .map { it.getAll(Document::class.java, filter) }
            .flatMap { it }
            .filter { it.DocumentLines.none { it.BaseType == 203 } }
            .onEach { it.preencheDesonerado(impostosDesonerados.ids) }
            .sortedWith(compareBy(
                { it.docDate },
                { it.docObjectCode?.ordinal }
            ))
    }

    /**
     * Grava SO o status. Antes ia o contrato inteiro, linhas inclusive: sem o header
     * B1S-ReplaceCollectionsOnPatch o Service Layer faz merge das linhas pelo LineId, e um PATCH
     * de status nao tem motivo para tocar nelas.
     */
    fun atualizar(docEntry: Int, status: Status, anterior: Status, autor: IdentidadePortal? = null, motivo: String? = null) {
        contratos.update(mapOf("U_status" to status), docEntry.toString())
        if (anterior != status)
            historico?.registrar(docEntry, TipoEventoContrato.STATUS_ALTERADO,
                detalhe = "De $anterior para $status" + (motivo?.let { ": $it" } ?: ""), autor = autor)
    }

    /** Volta o contrato para aberto se as entregas dele nao fecham mais. Nulo = nada mudou. */
    fun reabrirSeEntregaDesfeita(docEntry: Int, autor: IdentidadePortal? = null, motivo: String? = null): Status? {
        val contrato = contratos.getById(docEntry).tryGetValue<Contrato>()
        val novo = contrato.statusRegredido(entregas(docEntry)) ?: return null
        logger.warn("Contrato {} volta de {} para {}: devolucao ou cancelamento desfez parte das entregas.",
            docEntry, contrato.U_status, novo)
        atualizar(docEntry, novo, contrato.U_status, autor, motivo)
        return novo
    }

    /**
     * Candidatos da tela: entregue/concluido com devolucao de entrega ou nota cancelada em qualquer data
     * e entrega liquida diferente do contratado. A conta e a mesma de [entregas] + Contrato.tudoEntregue,
     * mas em SQL (a tela nao pode fazer duas idas ao Service Layer por contrato); o [aplicar] refaz pelo
     * Service Layer antes de gravar.
     */
    fun revisar(): List<ContratoRevisaoStatus> =
        odbc.consultar(sqlRevisao, emptyMap(), 10_000).rows
            .groupBy { it["DocEntry"].toString().toBigDecimal().intValueExact() }
            .map { (docEntry, linhas) ->
                val primeira = linhas.first()
                ContratoRevisaoStatus(docEntry, primeira["DocNum"]?.toString()?.toBigDecimal()?.intValueExact(),
                    primeira["Cliente"]?.toString(), primeira["Nome"]?.toString(),
                    primeira["Filial"]?.toString()?.toBigDecimal()?.intValueExact(), primeira["Status"].toString(),
                    linhas.map { ItemRevisaoStatus(it["Item"].toString(), decimal(it["Contratado"]), decimal(it["Entregue"])) })
            }
            .filter { c -> c.itens.any { (it.entregue - it.contratado).abs() >= BigDecimal("0.0001") } }
            .sortedBy { it.contrato }

    fun aplicar(docEntry: Int): ResultadoRevisaoStatus = try {
        when (val novo = reabrirSeEntregaDesfeita(docEntry, motivo = "revisao de status na sanitizacao")) {
            null -> ResultadoRevisaoStatus(docEntry, "IGNORADO", "As entregas do contrato fecham com o contratado (ou ele nao esta entregue/concluido); nada alterado.")
            else -> ResultadoRevisaoStatus(docEntry, "APLICADO", "Contrato voltou para $novo.")
        }
    } catch (e: Exception) {
        logger.error("Revisao de status do contrato {} falhou", docEntry, e)
        ResultadoRevisaoStatus(docEntry, "ERRO", e.message ?: "Falha ao revisar o contrato")
    }

    private fun decimal(valor: Any?) = valor?.toString()?.toBigDecimal() ?: BigDecimal.ZERO
}
