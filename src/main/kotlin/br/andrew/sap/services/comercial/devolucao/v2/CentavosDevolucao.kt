package br.andrew.sap.services.comercial.devolucao.v2

import JournalEntry
import JournalEntryLines
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.transaction.TransactionCodeTypes
import java.math.BigDecimal

/**
 * Centavos que sobram ou faltam quando as devolucoes de uma nota se completam. O SAP acerta o total da ORIN que devolve a
 * nota inteira (visto em HMG em 2026-12-22); aqui e a protecao para as que ficaram com diferenca mesmo assim, como as
 * 3 notas de producao com -0,01 e +0,03.
 *  - Devolvido a mais: o credito fica com o cliente, em aberto na propria ORIN. Nunca vira ganho (decisao do usuario de
 *    2026-12-22), por isso o VFDV para no que resta da reclassificacao.
 *  - Devolvido a menos: a diferenca vai para a conta de perda; nao se cobra do adiantamento uma nota sem mercadoria.
 * Acima da tolerancia nao e arredondamento: para para analise.
 */
object CentavosDevolucao {
    val TOLERANCIA: BigDecimal = BigDecimal("0.10")

    fun residuo(valor: BigDecimal) = valor.signum() > 0 && valor <= TOLERANCIA
}

/**
 * Perda de centavos da nota (AROU): debito na conta de perda, credito na redutora do cliente. O comeco do [memo] e a chave
 * das consultas da redutora (devolucao-entrega-partidas-redutora.sql, papel SPREAD).
 */
internal fun lancamentoPerdaCentavos(nota: Invoice, valor: BigDecimal, contaPerda: String, contaControle: String, memo: String): JournalEntry {
    val filial = nota.getBPL_IDAssignedToInvoice().toIntOrNull() ?: throw IllegalStateException("Nota sem filial")
    val cc = nota.DocumentLines.firstOrNull { it.CostingCode != null && it.CostingCode2 != null }
        ?: throw IllegalStateException("Nota ${nota.docNum} sem centro de custo nas linhas; não é possível lançar o ajuste de spread")
    return JournalEntry(listOf(
        JournalEntryLines(contaPerda, valor.toDouble(), 0.0, filial, cc.CostingCode, cc.CostingCode2),
        JournalEntryLines(contaControle, 0.0, valor.toDouble(), filial, cc.CostingCode, cc.CostingCode2).also { it.ShortName = nota.CardCode },
    ), memo).also {
        it.TransactionCode = TransactionCodeTypes.AROU.toString()
        it.Reference = nota.docNum
    }
}
