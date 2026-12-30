package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.descricao
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.DocumentTypes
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
import org.springframework.beans.factory.annotation.Value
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
 * ConcluiContratosSchedule, pela devolucao de entrega do portal e pela tela de sanitizacao.
 */
@Service
class StatusContratoVendaFuturaService(
    private val contratos: ContratoVendaFuturaService,
    private val invoiceService: InvoiceService,
    private val creditNotesService: CreditNotesService,
    private val impostosDesonerados: ImpostosDesonerados,
    private val odbc: OdbcClient,
    @Value("\${venda-futura.adiantamento-item:}") private val itemApropriacao: String = "",
) {
    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    /** Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var catalogo: br.andrew.sap.services.comercial.correcao.CatalogoCorrecoes? = null

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var trava: TravaContratoVendaFutura

    private val logger = LoggerFactory.getLogger(StatusContratoVendaFuturaService::class.java)
    private val sqlRevisao by lazy { SqlResource.carregar("odbc/contratos-status-revisao.sql") }

    /**
     * Notas de entrega (U_entrega_vf = 1, com ou sem saque direto do adiantamento) e devolucoes do contrato. A devolucao da
     * entrega com saque traz o mesmo saque: sem ela, o contrato 745 (nota devolvida e entregue de novo) contava 320 de 160.
     * A lista e a da aba Entregas, com todos os documentos; o limite da devolucao em dobro fica em Contrato.tudoEntregue.
     */
    fun entregas(idContrato: Int): List<Document> {
        val saque = "DownPaymentAmountSC"
        return creditNotesService.getAll(Document::class.java, doContrato(idContrato, Predicate(saque, 0, Condicao.EQUAL)))
            .plus(invoiceService.getAll(Document::class.java, doContrato(idContrato, Predicate("U_entrega_vf", "1", Condicao.EQUAL))))
            // a devolucao da nota de apropriacao tambem tem saque
            .plus(creditNotesService.getAll(Document::class.java, doContrato(idContrato, Predicate(saque, 0, Condicao.GREAT)))
                .filter { d -> d.DocumentLines.none { it.ItemCode == itemApropriacao } })
            .filter { it.DocumentLines.none { it.BaseType == 203 } }
            .also { marcarDevolvidasSemBase(idContrato, it) }
            .onEach { it.preencheDesonerado(impostosDesonerados.ids) }
            .sortedWith(compareBy(
                { it.docDate },
                { it.docObjectCode?.ordinal }
            ))
    }

    /** Devolucao sem documento base nao diz de qual nota e: vale a conciliacao entre as duas. So consulta quando ha uma. */
    private fun marcarDevolvidasSemBase(idContrato: Int, documentos: List<Document>) {
        val (devolucoes, notas) = documentos.partition { it.docObjectCode == DocumentTypes.oCreditNotes }
        if (devolucoes.none { d -> d.DocumentLines.none { it.BaseType == DocumentTypes.oInvoices.value } }) return
        val devolvidas = odbc.consultar(SqlResource.carregar("odbc/notas-devolvidas-sem-base.sql"), mapOf("contrato" to idContrato), 1000).rows
            .map { it["Nota"].toString().toBigDecimal().intValueExact() }.toSet()
        notas.filter { it.docEntry in devolvidas }.forEach { it.devolvidaSemBase = true }
    }

    private fun doContrato(idContrato: Int, tipo: Predicate) = Filter(
        Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL),
        Predicate("U_venda_futura", idContrato, Condicao.EQUAL), tipo)

    /**
     * Grava SO o status. Antes ia o contrato inteiro, linhas inclusive: sem o header
     * B1S-ReplaceCollectionsOnPatch o Service Layer faz merge das linhas pelo LineId, e um PATCH
     * de status nao tem motivo para tocar nelas.
     */
    fun atualizar(docEntry: Int, status: Status, anterior: Status, autor: IdentidadePortal? = null, motivo: String? = null) {
        contratos.update(mapOf("U_status" to status), docEntry.toString())
        if (anterior != status)
            historico?.registrar(docEntry, TipoEventoContrato.STATUS_ALTERADO,
                detalhe = "De ${anterior.descricao()} para ${status.descricao()}" + (motivo?.let { ": $it" } ?: ""), autor = autor)
    }

    /** O usuario decidiu que a situacao deste contrato nao muda ([br.andrew.sap.services.comercial.correcao.ContratoExcluido.manterStatus]). */
    fun mantido(docEntry: Int): Boolean = catalogo?.mantemStatus(docEntry) == true

    /** Volta o contrato para aberto se as entregas dele nao fecham mais. Nulo = nada mudou. */
    fun reabrirSeEntregaDesfeita(docEntry: Int, autor: IdentidadePortal? = null, motivo: String? = null,
                                  verificar: () -> Unit = {}): Status? {
        if (mantido(docEntry)) return null
        val contrato = contratos.getById(docEntry).tryGetValue<Contrato>()
        val novo = contrato.statusRegredido(entregas(docEntry)) ?: return null
        logger.warn("Contrato {} volta de {} para {}: devolucao ou cancelamento desfez parte das entregas.",
            docEntry, contrato.U_status, novo)
        verificar()
        atualizar(docEntry, novo, contrato.U_status, autor, motivo)
        return novo
    }

    /**
     * Candidatos da tela: entregue/concluido com devolucao de entrega ou nota cancelada em qualquer data
     * e com quantidade ainda a entregar. A conta e a mesma de [entregas] + Contrato.statusRegredido,
     * mas em SQL (a tela nao pode fazer duas idas ao Service Layer por contrato); o [aplicar] refaz pelo
     * Service Layer antes de gravar.
     */
    fun revisar(): List<ContratoRevisaoStatus> =
        odbc.consultar(sqlRevisao, mapOf("apropriacao" to itemApropriacao), 10_000).rows
            .groupBy { it["DocEntry"].toString().toBigDecimal().intValueExact() }
            .map { (docEntry, linhas) ->
                val primeira = linhas.first()
                ContratoRevisaoStatus(docEntry, primeira["DocNum"]?.toString()?.toBigDecimal()?.intValueExact(),
                    primeira["Cliente"]?.toString(), primeira["Nome"]?.toString(),
                    primeira["Filial"]?.toString()?.toBigDecimal()?.intValueExact(), primeira["Status"].toString(),
                    linhas.map { ItemRevisaoStatus(it["Item"].toString(), decimal(it["Contratado"]), decimal(it["Entregue"])) })
            }
            .filterNot { mantido(it.contrato) }
            .filter { c -> c.itens.any { it.contratado - it.entregue >= BigDecimal("0.0001") } }
            .sortedBy { it.contrato }

    fun aplicar(docEntry: Int): ResultadoRevisaoStatus = try {
        trava.executar(docEntry) { verificar ->
        when (val novo = reabrirSeEntregaDesfeita(docEntry, motivo = "revisão de status na sanitização", verificar = verificar)) {
            null -> ResultadoRevisaoStatus(docEntry, "IGNORADO", "As entregas do contrato fecham com o contratado (ou ele não está entregue/concluído); nada alterado.")
            else -> ResultadoRevisaoStatus(docEntry, "APLICADO", "Contrato voltou para ${novo.descricao()}.")
        }
        }
    } catch (e: Exception) {
        logger.error("Revisao de status do contrato {} falhou", docEntry, e)
        ResultadoRevisaoStatus(docEntry, "ERRO", e.message ?: "Falha ao revisar o contrato")
    }

    private fun decimal(valor: Any?) = valor?.toString()?.toBigDecimal() ?: BigDecimal.ZERO
}
