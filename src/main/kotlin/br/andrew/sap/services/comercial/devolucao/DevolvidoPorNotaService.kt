package br.andrew.sap.services.comercial.devolucao

import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonUnwrapped
import org.springframework.stereotype.Service
import java.math.BigDecimal

/** Quanto do item desta nota ja voltou e quanto ainda pode ser devolvido. */
data class ItemDevolvidoDaNota(val item: String, val faturado: BigDecimal, val devolvido: BigDecimal) {
    val disponivel: BigDecimal get() = faturado - devolvido
}

data class DevolvidoDaNota(val itens: List<ItemDevolvidoDaNota>) {
    /** Nao sobrou nada para devolver em nenhum item. */
    val completo: Boolean get() = itens.all { it.disponivel.signum() <= 0 }
}

/** Documento da aba Entregas, com os mesmos campos de antes, e [devolvido]: nulo na devolucao, na nota que nao e de entrega e quando nao foi lido. */
@JsonInclude(JsonInclude.Include.ALWAYS)
class EntregaContrato(@get:JsonUnwrapped val documento: Document, val devolvido: DevolvidoDaNota?)

/**
 * Reparte entre as notas de entrega o que Contrato.entregueLiquido e o saldo contam por contrato: por item, as devolucoes ate a
 * quantidade das notas que voltaram. Cada nota recebe primeiro as devolucoes copiadas dela, depois as sem documento base
 * conciliadas com ela (contrato 100), e o que sobrar vai para as outras que voltaram, da mais antiga para a mais nova.
 */
@Service
class DevolvidoPorNotaService(private val odbc: OdbcClient) {
    fun consultar(contrato: Int): Map<Int, DevolvidoDaNota> =
        odbc.consultar(SqlResource.carregar("odbc/devolvido-por-nota.sql"), mapOf("contrato" to contrato), 5000).rows.map(::linha)
            .groupBy { it.item }.values.flatMap(::repartir)
            .groupBy({ it.first }, { it.second }).mapValues { (_, itens) -> DevolvidoDaNota(itens.sortedBy { it.item }) }

    private class Linha(val nota: Int, val item: String, val faturado: BigDecimal, val copiado: BigDecimal,
                        val conciliado: BigDecimal, val voltou: Boolean, val devolvidoNoContrato: BigDecimal)

    private fun repartir(notas: List<Linha>): List<Pair<Int, ItemDevolvidoDaNota>> {
        val devolvido = notas.map { it.copiado.min(it.faturado) }.toMutableList()
        var resta = notas.first().devolvidoNoContrato - devolvido.fold(BigDecimal.ZERO, BigDecimal::add)
        fun distribuir(limite: (Linha) -> BigDecimal) = notas.forEachIndexed { i, nota ->
            if (!nota.voltou) return@forEachIndexed
            val parte = (nota.faturado - devolvido[i]).min(limite(nota)).min(resta).max(BigDecimal.ZERO)
            devolvido[i] += parte
            resta -= parte
        }
        distribuir { it.conciliado }
        distribuir { it.faturado }
        return notas.mapIndexed { i, nota -> nota.nota to ItemDevolvidoDaNota(nota.item, nota.faturado, devolvido[i]) }
    }

    private fun linha(row: Map<String, Any?>): Linha {
        fun valor(campo: String) = requireNotNull(row[campo]) { "Devolvido por nota sem $campo" }.toString()
        fun decimal(campo: String) = valor(campo).toBigDecimal()
        return Linha(decimal("Nota").intValueExact(), valor("Item"), decimal("Faturado"), decimal("Copiado"), decimal("Conciliado"),
            decimal("Voltou").signum() != 0, decimal("DevolvidoNoContrato"))
    }
}
