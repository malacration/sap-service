package br.andrew.sap.services.comercial

import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal

/** Uma linha de odbc/contratos-pernas-soltas.sql. [valor] so existe no tipo LIVRE. */
data class PernaSolta(val tipo: String, val documento: String, val valor: BigDecimal = BigDecimal.ZERO)

/**
 * "Com problemas (pernas soltas)" da lista de contratos: lancamento de entrega ou devolucao que ficou sem o par dele. So mostra; quem
 * corrige e a "Correcao de pendencias" e as rotinas, com as conferencias delas. As contas de cada nota sao as de [NotaIntegridade].
 *
 * Fica de fora de proposito o que nao e perna solta: entrega esperando o cliente pagar, sobra de adiantamento sem uso, adiantamento
 * pago fora do contrato, nota de saque direto (nao tem reclassificacao) e nota fechada a mao no SAP sem apropriacao.
 */
@Service
class PernasSoltasContratoService(
    private val odbc: OdbcClient,
    private val integridade: IntegridadeContratoVendaFutura,
    @Value("\${venda-futura.spread-maximo:1.00}") private val spreadMaximo: BigDecimal,
) {
    /** Contrato -> o que esta solto nele, no texto da tela. Quem nao tem problema nao aparece. O sap-odbc cancela cada consulta em [segundos]. */
    fun problemas(contratos: Collection<Int>, segundos: Int): Map<Int, List<String>> = contratos.distinct().chunked(LOTE).map { doLote(it, segundos) }
        .fold(emptyMap()) { todos, lote -> todos + lote }

    private fun doLote(contratos: List<Int>, segundos: Int): Map<Int, List<String>> {
        val leituraNotas = Leitura { integridade.notasPorContrato(contratos, segundos) }
        val soltas = odbc.consultarAte(segundos, SqlResource.carregar("odbc/contratos-pernas-soltas.sql"), mapOf("contratos" to contratos), MAX_LINHAS).rows
            .groupBy({ it["Contrato"].toString().toBigDecimal().intValueExact() }) {
                PernaSolta(it["Tipo"].toString(), it["Documento"].toString(), it["Valor"].toString().toBigDecimal())
            }
        val notas = leituraNotas.ler()
        return contratos.associateWith { avaliar(notas[it].orEmpty(), soltas[it].orEmpty(), spreadMaximo) }.filterValues { it.isNotEmpty() }
    }

    companion object {
        private const val LOTE = 2000
        private const val MAX_LINHAS = 10_000

        internal fun avaliar(notas: List<NotaIntegridade>, soltas: List<PernaSolta>, spreadMaximo: BigDecimal): List<String> {
            val livre = soltas.filter { it.tipo == "LIVRE" }.fold(BigDecimal.ZERO) { s, p -> s + p.valor }
            return (soltas.mapNotNull(::texto) + notas.flatMap { problemas(it, livre, spreadMaximo) }).distinct()
        }

        private fun texto(p: PernaSolta): String? = when (p.tipo) {
            "CANCELADA_RECLASSIFICADA" -> "NF ${p.documento} cancelada, com o lançamento da entrega ainda em aberto"
            "CANCELADA_APROPRIADA" -> "NF ${p.documento} cancelada, com o adiantamento ainda usado por ela"
            "DEVOLVIDA_SEM_BASE" -> devolvidaAberta(p.documento)
            "DEVOLVIDA_SEM_ESTORNO" -> "NF ${p.documento} devolvida sem o estorno da entrega"
            "ADIANTAMENTO_DEVOLVIDO" -> "Adiantamento ${p.documento} devolvido, mas ainda ligado ao contrato"
            "LIVRE" -> null
            else -> throw IllegalStateException("Perna solta desconhecida: ${p.tipo}")
        }

        private fun devolvidaAberta(nota: String) = "NF $nota devolvida, com lançamentos ainda em aberto"

        private fun problemas(n: NotaIntegridade, livre: BigDecimal, spreadMaximo: BigDecimal): List<String> {
            val nf = "NF ${n.docNum}"
            return listOfNotNull(
                "$nf com ${n.reclassificacoes} lançamentos de entrega; devia ter um".takeIf { n.reclassificacoes > 1 },
                "$nf usou adiantamento ${n.apropriacoes} vezes".takeIf { n.apropriacoes > 1 },
                "$nf devolvida acima do valor dela".takeIf { n.liquido.signum() < 0 },
                "$nf devolvida, com o adiantamento ainda usado por ela"
                    .takeIf { n.devolucoes > 0 && n.apropriacoes == 1 && n.apropriado > n.liquido.max(BigDecimal.ZERO) },
                when {
                    n.fechada -> null
                    n.devolucoes > 0 && n.liquido.signum() <= 0 -> devolvidaAberta(n.docNum)
                    n.apropriacoes > 0 -> "$nf já paga com adiantamento, com lançamentos ainda em aberto"
                    // o adiantamento quitado cobre a nota inteira e ela continua esperando; sem ele, so falta o cliente pagar
                    n.aCobrar.signum() > 0 && livre.signum() > 0 && n.aCobrar <= livre + spreadMaximo ->
                        "$nf entregue e ainda não conciliada com o adiantamento já pago"
                    else -> null
                })
        }
    }
}
