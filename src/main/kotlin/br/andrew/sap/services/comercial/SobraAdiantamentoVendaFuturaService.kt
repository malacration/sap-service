package br.andrew.sap.services.comercial

import JournalEntry
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.adiantamento.ApropriacaoAdiantamento
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal

/** Adiantamento com saldo de centavos parado (aba Pendentes de Baixa, acerto manual). */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
data class SobraAdiantamento(val DocEntry: Int?, val DocNum: String?, val Sobra: BigDecimal)

/**
 * Apropriacao automatica da entrega e sobra de centavos do adiantamento (ClickUp 17tvzmuy3nx).
 *
 * A sobra e do cliente: fica no adiantamento, inclusive centavos, para ser devolvida a ele ou usada em outro
 * contrato dele. Nunca vira ganho da empresa (decisao do usuario de 2026-12-22).
 */
@Service
class SobraAdiantamentoVendaFuturaService(
    private val adiantamentoService: DownPaymentService,
    private val apropriacaoService: ApropriacaoVendaFuturaService,
    private val contratoService: ContratoVendaFuturaService,
    private val odbc: OdbcClient,
    @Value("\${venda-futura.spread-maximo:1.00}") private val spreadMaximo: BigDecimal,
) {
    /**
     * Apropria a entrega (schedule). Devolve null quando os adiantamentos nao cobrem a nota (fica
     * para a baixa com spread, como antes).
     */
    fun apropriar(invoice: Invoice, journalReclassificado: JournalEntry): Document? {
        val adiantamentos = adiantamentoService.adiantamentosAbertos(invoice)
        val resultado = ApropriacaoAdiantamento(invoice, adiantamentos).calcular()
        // Antes da cobertura: o ganho lancado por versao antiga e uma perna solta mesmo quando nao da para apropriar
        val ganhos = ganhosAnteriores(invoice)
        check(ganhos.isEmpty()) {
            "Existe lançamento de ganho de sobra (${ganhos.joinToString()}) para a nota ${invoice.docNum}; " +
                "a sobra e do cliente, estorne no SAP"
        }
        // Antes da cobertura: a apropriacao que parou sem conciliar ja sacou os adiantamentos, que nao aparecem mais livres
        apropriacaoService.retomar(invoice, journalReclassificado)?.let { return it }
        if (resultado.diferenca.signum() != 0 || resultado.downPayments.isEmpty())
            return null
        return apropriacaoService.conciliar(invoice, journalReclassificado, resultado.downPayments,
            verificarEntregaAutomatica = true)
    }

    /**
     * Adiantamentos do contrato com saldo de ate `spread-maximo` quando nenhuma entrega pode mais
     * usar esse saldo. Somente leitura; o acerto dos casos existentes e manual.
     */
    fun listarSobras(idContrato: Int): List<SobraAdiantamento> {
        val contrato = contratoService.getById(idContrato.toString()).tryGetValue<Contrato>()
        val sobras = adiantamentoService.adiantamentosAbertos(contrato.U_cardCode, idContrato)
            .filter { it.adiantamentoDisponivel().signum() > 0 }
        val total = sobras.fold(BigDecimal.ZERO) { acc, it -> acc + it.adiantamentoDisponivel() }
        if (sobras.isEmpty() || total > spreadMaximo || outrasEntregas(idContrato, nota = 0).isNotEmpty())
            return listOf()
        return sobras.map { SobraAdiantamento(it.docEntry, it.docNum, it.adiantamentoDisponivel()) }
    }

    private fun outrasEntregas(contrato: Int, nota: Int): List<Map<String, Any?>> =
        odbc.consultar(
            SqlResource.carregar("odbc/venda-futura-outras-entregas-abertas.sql"),
            mapOf("contrato" to contrato, "nota" to nota), 50
        ).rows

    /** Lancamentos de ganho ainda validos, gravados pelas versoes que absorviam a sobra (AROU com este memo). */
    private fun ganhosAnteriores(invoice: Invoice): List<Int> {
        val filial = invoice.getBPL_IDAssignedToInvoice().toIntOrNull()
            ?: throw Exception("Nota ${invoice.docNum} sem filial")
        return odbc.consultar(SqlResource.carregar("odbc/lancamento-ativo-por-memo.sql"), mapOf(
            "referencia" to (invoice.docNum ?: throw Exception("Nota sem DocNum")),
            "codigo" to TransactionCodeTypes.AROU.toString(),
            "memo" to "Sobra adt NF ${invoice.docNum} Cont ${invoice.U_venda_futura}",
            "filial" to filial), 10).rows.map { it["TransId"].toString().toBigDecimal().intValueExact() }
    }
}
