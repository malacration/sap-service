package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource

/** [codigo] = o que vale (VFET ou VFEC), diferente do rotulo no SAP. [aberta] = a conta redutora ainda tem debito em aberto. */
data class CodigoDivergente(val codigo: String, val aberta: Boolean)

/**
 * O SAP recusa trocar o TransCode de um lancamento de mes bloqueado, e a recusa desfaz o lote inteiro. Quem grava pergunta
 * antes ([mesesBloqueados]) e deixa o rotulo como esta; quem le usa o codigo que vale, tirado das conciliacoes
 * (odbc/trecho/codigo-reclassificacao.sql).
 */
object CodigoReclassificacao {
    fun mesesBloqueados(odbc: OdbcClient, lancamentos: Collection<Int>): Set<Int> {
        if (lancamentos.isEmpty()) return emptySet()
        return odbc.consultar(SqlResource.carregar("odbc/lancamentos-mes-bloqueado.sql"),
            mapOf("lancamentos" to lancamentos.distinct()), 5000).rows.map { it.transId() }.toSet()
    }

    /** So as que divergem do rotulo; quem nao esta aqui vale pelo TransCode do SAP. */
    fun divergentes(odbc: OdbcClient): Map<Int, CodigoDivergente> =
        odbc.consultar(SqlResource.carregar("odbc/reclassificacoes-codigo-divergente.sql"), emptyMap(), 5000).rows
            .associate { it.transId() to CodigoDivergente(it["Codigo"].toString(), it["Aberta"] == "S") }

    private fun Map<String, Any?>.transId() = this["TransId"].toString().toBigDecimal().intValueExact()
}
