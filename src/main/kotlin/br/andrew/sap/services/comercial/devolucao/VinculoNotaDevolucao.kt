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
    val notasReferenciadas = referencias.mapNotNull { referencia ->
        when (referencia.tipo) {
            null, "" -> throw SituacaoRecusadaException(semReferencias)
            "rot_SalesInvoice", "13" -> referencia.docEntry?.takeIf { it > 0 }
                ?: throw SituacaoRecusadaException(semReferencias)
            else -> null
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
