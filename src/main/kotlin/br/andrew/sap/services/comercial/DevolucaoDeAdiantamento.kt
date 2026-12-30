package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.sap.documents.CreditNotes
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.documents.CreditNotesService
import org.slf4j.Logger

// What the "devolver" and the replacement of an advance have in common: the rule, the bank read and the ORIN lookup.

/** null = the bank could not be read, which is never evidence that the boleto is cancelled. */
internal fun StatusBoletoAdiantamentoService.consultarOuNulo(docEntry: Int, filial: Int, logger: Logger): List<StatusBoletoAdiantamento>? =
    try { consultar(docEntry, filial) } catch (e: Exception) {
        logger.warn("BankPlus indisponivel para o adiantamento {}", docEntry, e)
        null
    }

/** Every boleto that is not "Cancelado", an unknown status included. */
internal fun List<StatusBoletoAdiantamento>.ativos() = filter { it.status?.trim()?.equals("Cancelado", true) != true }

/**
 * Why this advance cannot be returned; empty = it can. [boletos] null (bank not read) refuses.
 *
 * The PIX is the caller's: [ConferenciaPixAdiantamento.conferir], right before the write, settles a paid PIX and refuses.
 */
internal fun motivosParaNaoDevolver(snapshot: SnapshotCandidatoVinculo, boletos: List<StatusBoletoAdiantamento>?): List<String> =
    avaliarAdiantamentoParaSubstituir(AdiantamentoParaSubstituir(
        cancelado = snapshot.cancelado, devolvido = snapshot.devolvido, aberto = snapshot.aberto,
        pago = snapshot.pago, pagoCabecalho = snapshot.pagoCabecalho, pagoParcelas = snapshot.pagoParcelas,
        parcelasVerificadas = snapshot.parcelas > 0 && snapshot.parcelasInvalidas == 0,
        apropriado = snapshot.apropriado, conciliado = snapshot.conciliacoes > 0,
        bankplusVerificado = boletos != null, boletosStatus = boletos.orEmpty().map { it.status },
    )).map { motivo ->
        when {
            !motivo.startsWith("Boleto bancário") -> motivo
            boletos == null -> "Não foi possível consultar o boleto no banco"
            else -> "Boleto ativo no banco (" + boletos.ativos()
                .joinToString { "${it.status ?: "status desconhecido"}, nosso número ${it.nossoNumero ?: "-"}" } +
                "). Peça o cancelamento na cobrança e tente novamente."
        }
    }

/** Active ORINs (DocEntry) that returned the advance. */
internal fun SqlQueriesService.devolucoesDoAdiantamento(docEntry: Int): List<Int> =
    execute("devolucao-adiantamento.sql", Parameter("docEntry", docEntry))
        ?.tryGetValues<DocEntry>()?.mapNotNull { it.DocEntry } ?: emptyList()

internal fun CreditNotesService.documentoDevolucao(orin: Int): DocumentoGerado {
    val docNum = try { getById(orin).tryGetValue<CreditNotes>().docNum?.toIntOrNull() } catch (e: Exception) { null }
    return DocumentoGerado("DEVOLUCAO", orin, docNum)
}
