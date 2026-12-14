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
import br.andrew.sap.schedules.futura.ConciliacaoDevolucaoVf
import java.math.BigDecimal
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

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
    val apropriacaoVendaFuturaService: ApropriacaoVendaFuturaService,
    @Value("\${venda-futura.sequencia_adiantamento:-1}") val sequenceCode: Int,
    @Value("\${venda-futura.conta-adiantamento:none}") val contaAdiantamento: String,
    @Value("\${venda-futura.adiantamento-item:none}") val vfItemAdiantamento: String,
    @Value("\${venda-futura.conta-controle:none}") val contaControleRedutoraPassivo: String,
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
     * Apropriações de adiantamento vinculadas às notas de saída [baseInvoiceEntries]. Se não
     * estiver vazio, a reclassificação da entrega já foi apropriada (transcode VFEC).
     */
    fun apropriacoes(baseInvoiceEntries: List<Int>): List<Invoice> {
        return baseInvoiceEntries.flatMap { baseEntry ->
            val filter = Filter(
                Predicate("U_TX_DocEntryRef", baseEntry, Condicao.EQUAL),
                Predicate("SequenceCode", sequenceCode, Condicao.EQUAL),
            )
            this.inoviceService.get(filter).tryGetValues<Invoice>()
        }
    }

    fun memoVfdv(devolucao: Invoice) =
        "Reclassificação Devolução venda futura [${devolucao.U_venda_futura}]. NF Num ${devolucao.docNum}"

    /**
     * Concilia o que sobrou da NF devolvida (entrega VFET): NF/VFDV x VFET no cliente e VFET x VFDV na
     * conta-controle. Na duvida lanca excecao e nao grava: o schedule deixa a devolucao pendente
     * (U_conciliar_automatico = 1) e a apropriacao do adiantamento espera.
     */
    fun conciliarDevolucao(devolucao: Invoice, vfdv: JournalEntry, bases: List<Int>): Int {
        val baseInvoiceEntries = bases.distinct()
        if (baseInvoiceEntries.isEmpty()) return 0
        if (baseInvoiceEntries.size > 1)
            throw Exception("Devolucao NF ${devolucao.docNum} copiada de mais de uma nota ($baseInvoiceEntries): conciliacao automatica nao suportada, acerto manual")
        // saveOrRecouverReference acha o VFDV so por DocNum + codigo: confere que e o desta devolucao.
        val filial = devolucao.getBPL_IDAssignedToInvoice().toIntOrNull()
        if (vfdv.memo != memoVfdv(devolucao) || vfdv.journalEntryLines.any { it.getBPLID() != filial })
            throw Exception("VFDV ${vfdv.JdtNum} recuperado nao pertence a devolucao NF ${devolucao.docNum} do contrato [${devolucao.U_venda_futura}]")
        // So o VFDV desta devolucao entra; mais de um VFET aberto e ambiguo.
        val linhas = apropriacaoVendaFuturaService.lancamentosAbertos(baseInvoiceEntries.single())
            .filter { it.Origem != "VFDV" || it.TransId == vfdv.JdtNum }
        if (ConciliacaoDevolucaoVf.notaAmbigua(linhas))
            throw Exception("Mais de uma NF ativa com o mesmo DocNum, contrato e filial da entrega da devolucao NF ${devolucao.docNum}: acerto manual")
        if (linhas.filter { it.Origem == "VFET" }.map { it.TransId }.distinct().size > 1)
            throw Exception("Mais de um VFET aberto na entrega da devolucao NF ${devolucao.docNum}: acerto manual")
        val reconciliacoes = ConciliacaoDevolucaoVf.montar(linhas, contaControleRedutoraPassivo)
        // Cada linha aberta deste VFDV tem de ficar totalmente coberta (cobre tambem o VFET ainda inexistente);
        // senao nada e gravado e a devolucao fica pendente. Retry com so um ramo restante, coberto, passa.
        val reconciliado = reconciliacoes.flatMap { it.internalReconciliationOpenTransRows ?: listOf() }
            .groupBy { it.transId to it.transRowId }
            .mapValues { (_, v) -> v.sumOf { BigDecimal.valueOf(it.reconcileAmount ?: 0.0) }.setScale(2, java.math.RoundingMode.HALF_UP) }
        val descobertas = linhas.filter { it.Origem == "VFDV" }.filter {
            val aberto = (if (it.BalDueDeb.signum() > 0) it.BalDueDeb else it.BalDueCred).setScale(2)
            reconciliado[it.TransId to it.LineId] != aberto
        }
        if (descobertas.isNotEmpty())
            throw Exception("VFDV ${vfdv.JdtNum} ficaria com linhas abertas ${descobertas.map { it.LineId }} (devolucao NF ${devolucao.docNum}): acerto manual ou tenta de novo na proxima rodada")
        return reconciliacoes.onEach { internalReconciliationsService.save(it) }.size
    }

    /** [vfdv] lancado/recuperado e [apropriado] = a entrega ja teve adiantamento apropriado (VFEC); senao VFET. */
    data class EstornoResultado(val vfdv: JournalEntry, val apropriado: Boolean)

    fun estornar(devolucao: Invoice, baseInvoiceEntries: List<Int>): JournalEntry =
        estornarComDecisao(devolucao, baseInvoiceEntries).vfdv

    /**
     * Guarda do fluxo automatico (schedule), chamada antes de estornar: nada e lancado nem recuperado
     * se a devolucao for ambigua. Fora do estornar() para o fluxo do controller nao mudar.
     */
    fun validarAntesDeEstornar(devolucao: Invoice, baseInvoiceEntries: List<Int>) {
        // Antes de lancar qualquer coisa: devolucao copiada de mais de uma nota fica pendente.
        if (baseInvoiceEntries.distinct().size > 1)
            throw Exception("Devolucao NF ${devolucao.docNum} copiada de mais de uma nota ($baseInvoiceEntries): acerto manual")
        // saveOrRecouverReference acha o VFDV por DocNum + codigo. A unica colisao que passa na validacao
        // de memo e filial e a de mesmo DocNum, mesmo contrato e mesma filial (series diferentes).
        // DocNum repetido em outra filial ou contrato e normal e segue. Ambiguo => nao lanca nem recupera nada.
        val docNum = devolucao.docNum?.toIntOrNull() ?: throw Exception("Devolucao sem DocNum valido")
        val mesmoNumero = creditnotesservice.get(Filter(
            Predicate("DocNum", docNum, Condicao.EQUAL),
            Predicate("U_venda_futura", devolucao.U_venda_futura ?: throw Exception("Devolucao sem contrato de venda futura"), Condicao.EQUAL),
            Predicate("BPL_IDAssignedToInvoice", devolucao.getBPL_IDAssignedToInvoice().toIntOrNull() ?: throw Exception("Devolucao sem filial"), Condicao.EQUAL),
        )).tryGetValues<Map<String, Any?>>()
        if (mesmoNumero.size > 1)
            throw Exception("Mais de uma devolucao (inclusive cancelada) com o DocNum $docNum, mesmo contrato e mesma filial (series diferentes): acerto manual")
    }

    fun estornarComDecisao(devolucao: Invoice, baseInvoiceEntries: List<Int>): EstornoResultado {
        val apropriacoes = apropriacoes(baseInvoiceEntries)

        val filial = devolucao.getBPL_IDAssignedToInvoice()
        val docTotal = devolucao.DocTotal?.toDoubleOrNull() ?: throw Exception("valor Documento nao e valido")

        val deb = JournalEntryLines(
            devolucao.controlAccount ?: throw Exception("Lancamento sem conta controle"),
            docTotal, 0.0,
            filial.toIntOrNull() ?: throw Exception("Lancamento sem filial")
        ).also {
            it.ShortName = devolucao.CardCode
        }
        val cred = if (apropriacoes.isNotEmpty())
            JournalEntryLines(
                contaAdiantamento,
                0.0,
                docTotal,
                filial.toIntOrNull() ?: throw Exception("Lancamento sem filial")
            )
        else
            JournalEntryLines(
                contaControleRedutoraPassivo,
                0.0,
                docTotal,
                filial.toIntOrNull() ?: throw Exception("Lancamento sem filial")
            ).also {
                it.ShortName = devolucao.CardCode
            }

        val vfdv = journalEntriesService
            .saveOrRecouverReference(
                JournalEntry(
                    listOf(cred, deb),
                    memoVfdv(devolucao)
                ).also {
                    it.TransactionCode = TransactionCodeTypes.VFDV.toString()
                    it.Reference = devolucao.docNum
                })

        //Teve apropriacao entao fazer estorno do adiantamento
        if (apropriacoes.isNotEmpty()) {
            val cred = JournalEntryLines(
                devolucao.controlAccount ?: throw Exception("Lancamento sem conta controle"),
                0.0, docTotal,
                filial.toIntOrNull() ?: throw Exception("Lancamento sem filial")
            ).also {
                it.ShortName = devolucao.CardCode
            }
            val deb = JournalEntryLines(
                contaAdiantamento,
                docTotal,
                0.0,
                filial.toIntOrNull() ?: throw Exception("Lancamento sem filial")
            )
            val memo =
                "Baixa adiantamento com devolucao. venda futura [${devolucao.U_venda_futura}]. NF Num ${apropriacoes.first().docNum}"
            val devolucaoApropriacao = journalEntriesService
                .saveOrRecouverReference(JournalEntry(listOf(cred, deb), memo).also {
                    it.Reference = apropriacoes.first().docNum
                    it.TransactionCode = TransactionCodeTypes.AROU.toString()
                })

            //----- adiantamento ----

            if (vfItemAdiantamento == "none")
                throw Exception("O parametro [venda-futura.adiantamento-item] nao pode ser $vfItemAdiantamento")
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

            internalReconciliationsService.save(
                InternalReconciliationsBuilder(
                    adiantamentoSalvo,
                    devolucaoApropriacao
                ).build()
            )
        }
        return EstornoResultado(vfdv, apropriacoes.isNotEmpty())
    }
}
