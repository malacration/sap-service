package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.DownPaymentUnsetVendaFutura
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.VinculoAdiantamentoLog
import br.andrew.sap.services.batch.BatchId
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
class VinculoAdiantamentoPatch(private val id: Int, val U_venda_futura: Int, val comments: String) : BatchId {
    override fun getId(): String = id.toString()
}

private val SUFIXO_AUDITORIA = DateTimeFormatter.ofPattern("yyMMddHHmmssSSS")

/**
 * Audit Code, unique per operation: the time suffix lets the same pair be linked again after a manual
 * unlink. Idempotency does not depend on it (the operation id and the SAP state check cover retries).
 * UDT Code holds 50 characters (LiberacaoDesconto already stores 32-character UUIDs).
 */
fun codigoAuditoriaAdiantamento(prefixo: String, contrato: Int, docEntry: Int, agora: LocalDateTime) =
    "$prefixo$contrato-$docEntry-${agora.format(SUFIXO_AUDITORIA)}"

private const val LIMITE_COMENTARIO = 254
private const val LIMITE_MEMO = 50

/**
 * ODPI Comments holds 254 characters and SL refuses the whole changeset above it. The link
 * identification is kept; the advance's previous comments are cut first.
 */
fun comentarioVinculo(anterior: String?, identificacao: String): String {
    val id = identificacao.take(LIMITE_COMENTARIO)
    val espaco = LIMITE_COMENTARIO - id.length - 2
    val previo = anterior?.trim()?.takeIf { it.isNotEmpty() && espaco > 0 }?.take(espaco)
    return listOfNotNull(previo, id).joinToString("; ")
}

/** Only builds a changeset; callers must revalidate all snapshots while holding the contract lock. */
@Service
class VinculoAdiantamentoBatchFactory(
    private val downPayments: DownPaymentService,
    private val creditNotes: CreditNotesService,
    private val logs: VinculoAdiantamentoLogService,
) {
    fun montar(contrato: Int, novo: Document, antigos: List<Document>, log: VinculoAdiantamentoLog): BatchList {
        val novoEntry = requireNotNull(novo.docEntry) { "Adiantamento novo sem DocEntry" }
        val entries = antigos.map { requireNotNull(it.docEntry) { "Adiantamento anterior sem DocEntry" } }
        require(novoEntry !in entries && entries.toSet().size == entries.size) { "Adiantamentos duplicados" }
        require(log.U_Contrato == contrato && log.U_NovoEntry == novoEntry) { "Auditoria nao corresponde a operacao" }
        require(log.Code.isNotBlank() && log.Code.length <= 50) { "Codigo de auditoria invalido" }
        val novoNumero = requireNotNull(novo.docNum?.toIntOrNull()) { "Adiantamento novo sem DocNum" }
        val novoValor = BigDecimal(requireNotNull(novo.DocTotal) { "Adiantamento novo sem valor" })
        val historico = antigos.map { antigo ->
            mapOf("docEntry" to antigo.docEntry, "docNum" to requireNotNull(antigo.docNum))
        }
        val auditoria = log.copy(U_NovoNum = novoNumero, U_NovoValor = novoValor,
            U_Tipo = if (antigos.isEmpty()) "VINCULO" else "SUBSTITUICAO",
            U_Antigos = JacksonMappers.kotlin().writeValueAsString(historico), U_Devolucoes = null)
        val substituidos = antigos.joinToString(", ") { "Nº ${it.docNum} (DocEntry ${it.docEntry})" }
        val identificacao = "Vinculado ao contrato $contrato por ${log.U_UsuarioId} em ${log.U_Data} ${log.U_Hora}" +
            if (substituidos.isEmpty()) "" else "; substitui $substituidos"
        val observacao = comentarioVinculo(novo.comments, identificacao)
        val lote = BatchList().add(BatchMethod.PATCH, VinculoAdiantamentoPatch(novoEntry, contrato, observacao), downPayments)
        antigos.forEach { lote.add(BatchMethod.PATCH, DownPaymentUnsetVendaFutura(it), downPayments) }
        antigos.forEach { antigo ->
            val devolucao = downPayments.devolucaoAdiantamentoVendaFutura(antigo).also {
                it.U_TX_DocEntryRef = antigo.docEntry
                it.U_TX_DocTypeRef = 203
                it.comments = "Substituido pelo adiantamento ${novo.docNum} (DocEntry $novoEntry) no contrato $contrato"
                it.journalMemo = it.comments?.take(LIMITE_MEMO)
            }
            lote.add(BatchMethod.POST, devolucao, creditNotes)
        }
        return lote.add(BatchMethod.POST, auditoria, logs)
    }
}
