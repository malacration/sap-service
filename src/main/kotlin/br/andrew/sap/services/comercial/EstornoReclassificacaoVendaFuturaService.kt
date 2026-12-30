package br.andrew.sap.services.comercial
import JournalEntry
import JournalEntryLines
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.comercial.InternalReconciliationsBuilder
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.comercial.devolucao.v2.CentavosDevolucao
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Reversão da reclassificação de uma devolução de venda futura: lançamento contábil VFDV e,
 * quando houve apropriação de adiantamento na entrega, o estorno do adiantamento com a
 * respectiva reconciliação.
 *
 * A lógica vinha embutida em [ReclassificacaoEntregaVendaFuturaSchedule.estorno]. Foi
 * extraída para cá para poder ser reusada de forma síncrona pelo endpoint que vincula uma
 * devolução avulsa a um contrato ([br.andrew.sap.controllers.comercial.ContratoVendaFuturaController]).
 *
 * As apropriações de adiantamento a estornar são localizadas a partir das notas de saída
 * base ([baseInvoiceEntries]): no fluxo do schedule, essas notas vêm das linhas da própria
 * devolução (nota copiada, `BaseType == oInvoices`); no fluxo avulso, vêm da nota de saída
 * que o usuário informou explicitamente.
 */
@Service
class EstornoReclassificacaoVendaFuturaService(
    val journalEntriesService: JournalEntriesService,
    val internalReconciliationsService: InternalReconciliationsService,
    val inoviceService: InvoiceService,
    val creditnotesservice: CreditNotesService,
    val adiantamentoService: DownPaymentService,
    @Value("\${venda-futura.sequencia_adiantamento:-1}") val sequenceCode: Int,
    @Value("\${venda-futura.conta-adiantamento:none}") val contaAdiantamento: String,
    @Value("\${venda-futura.adiantamento-item:none}") val vfItemAdiantamento: String,
    @Value("\${venda-futura.conta-controle:none}") val contaControleRedutoraPassivo: String,
    private val odbc: OdbcClient,
) {

    val logger = LoggerFactory.getLogger(EstornoReclassificacaoVendaFuturaService::class.java)

    /**
     * Localiza as notas de saída base a partir das linhas da devolução copiada
     * (`BaseType == oInvoices`). Usado pelo schedule, onde a devolução é derivada da nota.
     */
    fun baseInvoiceEntriesFromDevolucao(devolucao: Invoice): List<Int> {
        return creditnotesservice.getById(devolucao.docEntry.toString())
            .tryGetValue<Invoice>().DocumentLines
            .filter { it.BaseType == DocumentTypes.oInvoices.value && it.BaseEntry != null }
            .mapNotNull { it.BaseEntry }
    }

    /**
     * Faz a reversão (VFDV) da [devolucao]. [baseInvoiceEntries] são os DocEntry das notas de
     * saída que originaram a entrega — usados para achar as apropriações de adiantamento a
     * estornar. Não altera `U_conciliar_automatico` (responsabilidade do chamador).
     *
     * Retorna o lançamento VFDV criado/recuperado, para que o chamador possa conciliá-lo com
     * a reclassificação inicial quando fizer sentido (fluxo avulso do controller).
     */
    /**
     * Apropriações de adiantamento ATIVAS vinculadas às notas de saída [baseInvoiceEntries]. Se não
     * estiver vazio, a reclassificação da entrega está apropriada (transcode VFEC).
     *
     * Só `CancelStatus = csNo`: a apropriação cancelada (csYes) e o documento de cancelamento
     * (csCancellation) copiam U_TX_DocEntryRef e SequenceCode, e sem o filtro uma entrega cuja
     * apropriação foi desfeita (devolução v2, sanitização) cairia no caminho antigo do [estornar]
     * (VFDV contra o adiantamento + novo ODPI), creditando o cliente duas vezes. Conferido em HMG:
     * NF 75633 devolvia a cancelada 273634 e o cancelamento 275214 sem o filtro.
     */
    fun apropriacoes(baseInvoiceEntries: List<Int>): List<Invoice> {
        return baseInvoiceEntries.flatMap { baseEntry ->
            val filter = Filter(
                Predicate("U_TX_DocEntryRef", baseEntry, Condicao.EQUAL),
                Predicate("SequenceCode", sequenceCode, Condicao.EQUAL),
                Predicate("CancelStatus", "csNo", Condicao.EQUAL),
            )
            this.inoviceService.get(filter).tryGetValues<Invoice>()
        }
    }

    /**
     * Legacy AROUs were keyed only by the appropriation number. One is accepted only when its reconciliation proves that it
     * belongs to other returns of the same invoice; without that proof, or when it is this return's, do not guess.
     */
    private fun verificarArouLegado(devolucao: Invoice, apropriacoes: List<Invoice>) {
        val filial = devolucao.getBPL_IDAssignedToInvoice().toIntOrNull()
            ?: throw IllegalStateException("Devolução sem filial")
        apropriacoes.forEach { apropriacao ->
            val numero = apropriacao.docNum ?: throw IllegalStateException("Apropriação sem número")
            val memo = "Baixa adiantamento com devolucao. venda futura [${devolucao.U_venda_futura}]. NF Num $numero"
            val antigos = journalEntriesService.get(Filter(
                Predicate("Reference", numero, Condicao.EQUAL),
                Predicate("TransactionCode", TransactionCodeTypes.AROU.toString(), Condicao.EQUAL),
                Predicate("Memo", memo, Condicao.EQUAL),
            )).tryGetValues<JournalEntry>().filter { it.getFilial() == filial && !deOutraDevolucao(it, apropriacao, devolucao) }
            check(antigos.isEmpty()) { "Existe AROU legado para a apropriação $numero; confira a devolução no SAP antes de prosseguir" }
        }
    }

    private fun deOutraDevolucao(arou: JournalEntry, apropriacao: Invoice, devolucao: Invoice): Boolean {
        val lancamento = arou.JdtNum ?: return false
        val nota = apropriacao.docEntry ?: return false
        val donas = odbc.consultar(SqlResource.carregar("odbc/arou-legado-devolucoes.sql"),
            mapOf("arou" to lancamento, "apropriacao" to nota), 200).rows
            .map { requireNotNull(it["Devolucao"]) { "Consulta do AROU legado sem Devolução" }.toString().toBigDecimal().intValueExact() }
        return donas.isNotEmpty() && devolucao.docEntry !in donas
    }

    internal fun arouDaDevolucao(devolucao: Invoice, linhas: List<JournalEntryLines>): JournalEntry {
        val docEntry = devolucao.docEntry ?: throw IllegalStateException("Devolução sem DocEntry")
        val docNum = devolucao.docNum ?: throw IllegalStateException("Devolução sem DocNum")
        return JournalEntry(linhas,
            "Baixa adiantamento devolucao VF [${devolucao.U_venda_futura}]. ORIN $docNum ($docEntry)").also {
            it.Reference = docNum
            it.TransactionCode = TransactionCodeTypes.AROU.toString()
        }
    }

    /**
     * Valor do VFDV contra a redutora: o total da devolucao, limitado ao que resta da reclassificacao da nota. Quando as
     * devolucoes de uma nota passam dela por centavos de arredondamento, o VFDV inteiro deixaria a redutora credora para
     * sempre; limitado, a reclassificacao fecha e o centavo fica como credito do cliente na propria ORIN (nunca ganho).
     *
     * O limite usa os VFDV ja lancados, nao os totais das ORINs: com duas devolucoes a processar, so a ultima e limitada.
     */
    private fun valorContraRedutora(devolucao: Invoice, bases: List<Int>, total: BigDecimal): BigDecimal {
        val nota = bases.distinct().singleOrNull() ?: return total
        val linhas = odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-estornos.sql"),
            mapOf("nota" to nota, "conta" to contaControleRedutoraPassivo), 200).rows
        fun Map<String, Any?>.decimal(campo: String) = requireNotNull(this[campo]) { "Consulta de estornos sem $campo" }.toString().toBigDecimal()
        val (propria, outras) = linhas.partition { it.decimal("Devolucao").intValueExact() == devolucao.docEntry }
        if (propria.size != 1 || linhas.any { it.decimal("Notas").compareTo(BigDecimal.ONE) != 0 }) return total
        val resta = propria.single().decimal("TotalNota") - outras.fold(BigDecimal.ZERO) { soma, it -> soma + it.decimal("Estornado") }
        val excesso = total - resta
        if (resta.signum() <= 0 || !CentavosDevolucao.residuo(excesso)) return total
        logger.warn("Devolucao {} passa em R$ {} do que resta da nota {}; VFDV de R$ {} e a diferenca fica como credito do cliente",
            devolucao.docNum, excesso, nota, resta)
        return resta
    }

    /**
     * [semApropriacao]: a devolucao do portal ja cancelou a apropriacao no mesmo changeset da ORIN; uma
     * apropriacao ativa que aparecer depois e a reapropriacao do saldo feita pela propria operacao, e o
     * caminho antigo (VFDV contra o adiantamento + ODPI novo) creditaria o cliente de novo na nova tentativa.
     */
    fun estornar(devolucao: Invoice, baseInvoiceEntries: List<Int>, semApropriacao: Boolean = false): JournalEntry {
        val apropriacoes = if (semApropriacao) listOf() else apropriacoes(baseInvoiceEntries)
        if (apropriacoes.isNotEmpty()) verificarArouLegado(devolucao, apropriacoes)

        val filial = devolucao.getBPL_IDAssignedToInvoice()
        val total = devolucao.DocTotal?.toBigDecimalOrNull() ?: throw Exception("O valor da devolução não é válido")
        val docTotal = (if (apropriacoes.isEmpty()) valorContraRedutora(devolucao, baseInvoiceEntries, total) else total).toDouble()

        val deb = JournalEntryLines(
            devolucao.controlAccount ?: throw Exception("Lançamento sem conta controle"),
            docTotal, 0.0,
            filial.toIntOrNull() ?: throw Exception("Lançamento sem filial")
        ).also {
            it.ShortName = devolucao.CardCode
        }
        val cred = if (apropriacoes.isNotEmpty())
            JournalEntryLines(
                contaAdiantamento,
                0.0,
                docTotal,
                filial.toIntOrNull() ?: throw Exception("Lançamento sem filial")
            )
        else
            JournalEntryLines(
                contaControleRedutoraPassivo,
                0.0,
                docTotal,
                filial.toIntOrNull() ?: throw Exception("Lançamento sem filial")
            ).also {
                it.ShortName = devolucao.CardCode
            }

        val vfdv = journalEntriesService
            .saveOrRecouverReference(
                JournalEntry(
                    listOf(cred, deb),
                    "Reclassificação Devolução venda futura [${devolucao.U_venda_futura}]. NF Num ${devolucao.docNum}"
                ).also {
                    it.TransactionCode = TransactionCodeTypes.VFDV.toString()
                    it.Reference = devolucao.docNum
                }, comMemo = true)

        //Teve apropriacao entao fazer estorno do adiantamento
        if (apropriacoes.isNotEmpty()) {
            val cred = JournalEntryLines(
                devolucao.controlAccount ?: throw Exception("Lançamento sem conta controle"),
                0.0, docTotal,
                filial.toIntOrNull() ?: throw Exception("Lançamento sem filial")
            ).also {
                it.ShortName = devolucao.CardCode
            }
            val deb = JournalEntryLines(
                contaAdiantamento,
                docTotal,
                0.0,
                filial.toIntOrNull() ?: throw Exception("Lançamento sem filial")
            )
            val devolucaoApropriacao = journalEntriesService
                .saveOrRecouverReference(arouDaDevolucao(devolucao, listOf(cred, deb)), comMemo = true)

            //----- adiantamento ----

            if (vfItemAdiantamento == "none")
                throw Exception("O parâmetro [venda-futura.adiantamento-item] não pode ser $vfItemAdiantamento")
            val linhas = listOf(Product(vfItemAdiantamento, "1", docTotal.toString()))
            val adiantamento = DownPayment(
                devolucao.CardCode,
                null,
                linhas,
                filial
            )
            adiantamento.U_venda_futura = devolucao.U_venda_futura
            adiantamento.journalMemo =
                "Reconhecimento de adiantamento de devolucao da VF [${devolucao.U_venda_futura}]. NF Num ${devolucao.docNum}"
            adiantamento.comments = adiantamento.journalMemo
            adiantamento.U_TX_DocEntryRef = devolucao.docEntry

            var adiantamentoSalvo =
                adiantamentoService.get(Filter("U_TX_DocEntryRef", devolucao.docEntry!!, Condicao.EQUAL))
                    .tryGetValues<DownPayment>().firstOrNull()
            if (adiantamentoSalvo == null)
                adiantamentoSalvo = adiantamentoService.save(adiantamento).tryGetValue<DownPayment>()

            // Retry after a later step failed: SAP has nothing left open to reconcile between the two.
            val adiantamentoEntry = checkNotNull(adiantamentoSalvo.docEntry) { "Adiantamento da devolução sem DocEntry" }
            val lancamento = checkNotNull(devolucaoApropriacao.JdtNum) { "AROU da devolução sem número" }
            if (internalReconciliationsService.reconciliacaoEntre(adiantamentoEntry, DocumentTypes.oDownPayments.value,
                    lancamento, OBJETO_LANCAMENTO).isEmpty())
                internalReconciliationsService.save(
                    InternalReconciliationsBuilder(
                        adiantamentoSalvo,
                        devolucaoApropriacao
                    ).build()
                )
        }
        return vfdv
    }

    companion object {
        /** ObjType do lancamento contabil (OJDT) na conciliacao interna. */
        private const val OBJETO_LANCAMENTO = 30
    }
}
