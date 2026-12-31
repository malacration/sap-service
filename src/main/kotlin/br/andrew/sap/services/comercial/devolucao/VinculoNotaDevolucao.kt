package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.comercial.PedidoRecusadoException
import br.andrew.sap.services.comercial.SituacaoRecusadaException

/** Retorna as bases de nota de saída após conferir as linhas e referências do GET completo da devolução. */
internal fun Invoice.validarNotaDaDevolucao(notaDocEntry: Int): Set<Int> {
    val numero = docNum ?: docEntry
    val semReferencias = "Não foi possível conferir as referências da devolução $numero no SAP"
    val referencias = documentReferences ?: throw SituacaoRecusadaException(semReferencias)
    val notasReferenciadas = referencias.mapNotNull {
        val referencia = it ?: throw SituacaoRecusadaException(semReferencias)
        when (referencia.tipo) {
            "rot_SalesInvoice", "13" -> referencia.docEntry?.takeIf { it > 0 }
                ?: throw SituacaoRecusadaException(semReferencias)
            in tiposSemNotaDeSaida -> null
            else -> throw SituacaoRecusadaException(semReferencias)
        }
    }.toSet()
    val basesDaDevolucao = DocumentLines
        .filter { it.BaseType == DocumentTypes.oInvoices.value }
        .mapNotNull { it.BaseEntry }
        .toSet()
    if ((basesDaDevolucao + notasReferenciadas).size > 1)
        throw PedidoRecusadoException("A devolução $numero tem mais de uma nota de saída. Faça uma devolução para cada nota.")

    val (itensComBase, itensSemBase) = DocumentLines.filter { !it.ItemCode.isNullOrBlank() }
        .partition { (it.BaseType ?: -1) > 0 && (it.BaseEntry ?: -1) > 0 }
    if (itensComBase.isNotEmpty() && itensSemBase.isNotEmpty())
        throw PedidoRecusadoException("A devolução $numero tem itens com e sem documento base. Faça devoluções separadas.")
    if (basesDaDevolucao.any { it != notaDocEntry })
        throw PedidoRecusadoException("A devolução $numero não foi gerada a partir da nota de saída selecionada")
    if (notasReferenciadas.any { it != notaDocEntry })
        throw PedidoRecusadoException("A devolução $numero referencia uma nota de saída diferente da selecionada")
    return basesDaDevolucao
}

// SAP Business One SDK Help: ReferencedObjectTypeEnum (todos os membros exceto rot_SalesInvoice).
private val tiposSemNotaDeSaida = setOf(
    "rot_ExternalDocument", "-1",
    "rot_SalesQuotation", "23",
    "rot_SalesOrder", "17",
    "rot_DeliveryNotes", "15",
    "rot_ReturnRequest", "234000031",
    "rot_Return", "16",
    "rot_DownPaymentIncoming", "203",
    "rot_SalesCreditNote", "14",
    "rot_CorrectionSalesInvoice", "165",
    "rot_SalesTaxInvoice", "280",
    "rot_PurchaseQuotation", "540000006",
    "rot_PurchaseOrder", "22",
    "rot_GoodsReceiptPO", "20",
    "rot_GoodsReturnRequest", "234000032",
    "rot_GoodsReturn", "21",
    "rot_DownPaymentOutgoing", "204",
    "rot_PurchaseInvoice", "18",
    "rot_PurchaseCreditNote", "19",
    "rot_CorrectionPurchaseInvoice", "163",
    "rot_PurchaseTaxInvoice", "281",
    "rot_LandedCosts", "69",
    "rot_IncomingPayments", "24",
    "rot_JournalEntry", "30",
    "rot_ProductionOrder", "202",
    "rot_InternalReconciliation", "321",
    "rot_OriginalInvoice", "13001",
    "rot_OriginalARDownPayment", "20301",
    "rot_PurchaseRequest", "1470000113",
    "rot_GoodsReceipt", "59",
    "rot_GoodsIssue", "60",
    "rot_InventoryTransferRequest", "1250000001",
    "rot_InventoryTransfer", "67",
    "rot_ChecksforPayment", "57",
    "rot_MaterialRevaluation", "162",
    "rot_InventoryCounting", "1470000065",
    "rot_InventoryPosting", "10000071",
    "rot_OutgoingPayments", "46",
)
