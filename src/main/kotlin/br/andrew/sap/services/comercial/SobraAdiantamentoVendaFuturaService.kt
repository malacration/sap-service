package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.rastreio.HistoricoContratoService
import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.comercial.DebOrCredt
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.adiantamento.ApropriacaoAdiantamento
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal

/** Adiantamento com saldo de centavos parado (aba Pendentes de Baixa, acerto manual). */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
data class SobraAdiantamento(val DocEntry: Int?, val DocNum: String?, val Sobra: BigDecimal)

/**
 * Sobra de centavos do adiantamento depois da apropriacao (ClickUp 17tvzmuy3nx).
 *
 * Quando o adiantamento passa da nota de entrega por alguns centavos, o schedule sacava so o total
 * da nota e os centavos ficavam no adiantamento sem nenhuma tela que os mostrasse. Agora, se o que
 * resta depois de cobrir a nota e no maximo `venda-futura.sobra-tolerancia` e nenhuma outra entrega
 * do contrato pode usar esse saldo (nota de entrega sem apropriacao ou pedido de retirada aberto),
 * saca tudo e lanca a diferenca como ganho: debito na conta controle do cliente, credito em
 * `venda-futura.conta-ganho-spread` (espelho da perda da baixa com spread). Sem a conta configurada,
 * ou se a consulta das outras entregas falhar, fica como antes (saca so o total da nota).
 *
 * A SBO_SP_VALIDACAO_VENDA_FUTURA (sap-sql) aceita apropriado ate o total da nota + a mesma tolerancia.
 */
@Service
class SobraAdiantamentoVendaFuturaService(
    private val adiantamentoService: DownPaymentService,
    private val apropriacaoService: ApropriacaoVendaFuturaService,
    private val journalEntriesService: JournalEntriesService,
    private val contratoService: ContratoVendaFuturaService,
    private val odbc: OdbcClient,
    @Value("\${venda-futura.sobra-tolerancia:0.10}") private val tolerancia: BigDecimal,
    @Value("\${venda-futura.spread-maximo:1.00}") private val spreadMaximo: BigDecimal,
    @Value("\${venda-futura.conta-controle:}") private val contaControle: String,
    @Value("\${venda-futura.conta-ganho-spread:}") private val contaGanhoSpread: String,
) {
    private val logger = LoggerFactory.getLogger(SobraAdiantamentoVendaFuturaService::class.java)

    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    init {
        require(tolerancia >= BigDecimal.ZERO && tolerancia <= spreadMaximo) {
            "venda-futura.sobra-tolerancia deve ficar entre 0 e venda-futura.spread-maximo"
        }
    }

    /**
     * Apropria a entrega (schedule). Devolve null quando os adiantamentos nao cobrem a nota (fica
     * para a baixa com spread, como antes).
     */
    fun apropriar(invoice: Invoice, journalReclassificado: JournalEntry): Document? {
        val adiantamentos = adiantamentoService.adiantamentosAbertos(invoice)
        val resultado = ApropriacaoAdiantamento(invoice, adiantamentos, toleranciaPara(invoice)).calcular()
        if (resultado.diferenca.signum() != 0 || resultado.downPayments.isEmpty())
            return null
        if (resultado.sobra.signum() == 0)
            return apropriacaoService.conciliar(invoice, journalReclassificado, resultado.downPayments)

        // conciliar() tambem barra, mas o lancamento de ganho viria antes e ficaria solto
        val existentes = apropriacaoService.apropriacoesAtivas(invoice)
        if (existentes.isNotEmpty())
            throw EntregaJaApropriadaException(
                "A entrega NF ${invoice.docNum} do contrato [${invoice.U_venda_futura}] ja foi apropriada " +
                    "(${existentes.joinToString { it.DocNum }}).")

        val ganho = lancarGanho(invoice, resultado.sobra)
        logger.info("Sobra de R$ {} do adiantamento absorvida como ganho de spread. NF {} contrato {} LC {}",
            resultado.sobra, invoice.docNum, invoice.U_venda_futura, ganho.JdtNum)
        return apropriacaoService.conciliar(
            invoice, journalReclassificado, resultado.downPayments,
            notaAdicionalMemo = "Sobra R$ ${resultado.sobra} como ganho",
            debitosExtras = ganho.getReconciliationRows(DebOrCredt.Debit)
        ).also {
            historico?.registrar(invoice.U_venda_futura, TipoEventoContrato.SOBRA_BAIXADA,
                DocumentoEvento("OINV", invoice.docEntry, invoice.docNum?.toIntOrNull()), valor = resultado.sobra,
                detalhe = "Sobra do adiantamento como ganho de spread no lancamento ${ganho.JdtNum}",
                autor = HistoricoContratoService.SISTEMA)
        }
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

    /**
     * Tolerancia de sobra para a apropriacao desta entrega: a configurada so quando ha conta de ganho e
     * nenhuma outra entrega do contrato pode usar o saldo; 0 em qualquer duvida. Publica para a
     * reapropriacao do saldo da devolucao seguir a mesma regra do schedule.
     */
    fun toleranciaPara(invoice: Invoice): BigDecimal {
        if (tolerancia.signum() == 0 || contaGanhoSpread.isBlank() || contaControle.isBlank())
            return BigDecimal.ZERO
        val contrato = invoice.U_venda_futura ?: return BigDecimal.ZERO
        val nota = invoice.docEntry ?: return BigDecimal.ZERO
        return try {
            if (outrasEntregas(contrato, nota).isEmpty()) tolerancia else BigDecimal.ZERO
        } catch (e: Exception) {
            logger.warn("Nao foi possivel conferir outras entregas do contrato {}; sobra nao absorvida", contrato, e)
            BigDecimal.ZERO
        }
    }

    private fun outrasEntregas(contrato: Int, nota: Int): List<Map<String, Any?>> =
        odbc.consultar(
            SqlResource.carregar("odbc/venda-futura-outras-entregas-abertas.sql"),
            mapOf("contrato" to contrato, "nota" to nota), 50
        ).rows

    /**
     * Lancamento de ganho da sobra (ainda nao gravado): debito na conta controle do cliente, credito na
     * conta de ganho, Ref1 = nota. [memo] comeca sempre com "Sobra adt NF " (a devolucao do portal
     * reconhece o lancamento por esse prefixo).
     */
    fun montarGanho(invoice: Invoice, sobra: BigDecimal, memo: String = memoGanho(invoice)): JournalEntry {
        require(memo.startsWith("Sobra adt NF ")) { "Memo do ganho da sobra fora do padrao" }
        val filial = invoice.getBPL_IDAssignedToInvoice().toIntOrNull()
            ?: throw Exception("Nota ${invoice.docNum} sem filial")
        val cc = invoice.DocumentLines.firstOrNull { !it.CostingCode.isNullOrBlank() && !it.CostingCode2.isNullOrBlank() }
            ?: throw Exception("Nota ${invoice.docNum} sem centro de custo nas linhas; nao e possivel lancar o ganho da sobra")
        if (contaGanhoSpread.isBlank() || contaControle.isBlank())
            throw Exception("Conta de ganho de spread ou conta controle de venda futura nao configurada")
        return JournalEntry(
            listOf(
                JournalEntryLines(contaControle, sobra.toDouble(), 0.0, filial, cc.CostingCode, cc.CostingCode2)
                    .also { it.ShortName = invoice.CardCode },
                JournalEntryLines(contaGanhoSpread, 0.0, sobra.toDouble(), filial, cc.CostingCode, cc.CostingCode2),
            ),
            memo
        ).also {
            it.TransactionCode = TransactionCodeTypes.AROU.toString()
            it.Reference = invoice.docNum
        }
    }

    fun memoGanho(invoice: Invoice) = "Sobra adt NF ${invoice.docNum} Cont ${invoice.U_venda_futura}"

    /**
     * Debito na conta controle do cliente (entra na reconciliacao com a VFET) e credito na conta de
     * ganho. Recupera o lancamento de uma tentativa anterior (mesma referencia, memo e filial), como
     * a baixa com spread faz com o de perda; valor diferente para a operacao.
     */
    private fun lancarGanho(invoice: Invoice, sobra: BigDecimal): JournalEntry {
        val filial = invoice.getBPL_IDAssignedToInvoice().toIntOrNull()
            ?: throw Exception("Nota ${invoice.docNum} sem filial")
        val memo = memoGanho(invoice)

        val anterior = journalEntriesService.getAll(
            JournalEntry::class.java,
            Filter(
                Predicate("Reference", invoice.docNum ?: "", Condicao.EQUAL),
                Predicate("TransactionCode", TransactionCodeTypes.AROU.toString(), Condicao.EQUAL),
            )
        ).filter { it.memo == memo && it.getFilial() == filial }
        if (anterior.size > 1)
            throw Exception("Mais de um lancamento de ganho de sobra para a nota ${invoice.docNum}; confira manualmente")

        val ganho = anterior.firstOrNull() ?: journalEntriesService.save(montarGanho(invoice, sobra, memo)).tryGetValue<JournalEntry>()

        val lancado = ganho.getReconciliationRows(DebOrCredt.Debit).sumOf { it.reconcileAmount() }
        if (BigDecimal.valueOf(lancado).compareTo(sobra) != 0)
            throw Exception("Lancamento de ganho ${ganho.JdtNum} da nota ${invoice.docNum} tem valor diferente da sobra (R$ $sobra); confira manualmente")
        return ganho
    }
}
