package br.andrew.sap.services.comercial

import br.andrew.sap.services.comercial.devolucao.v2.CentavosDevolucao
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/** Uma linha de odbc/integridade-contrato-venda-futura.sql: nota de entrega ativa do contrato e a conta redutora dela. */
data class NotaIntegridade(
    val docEntry: Int,
    val docNum: String,
    val total: BigDecimal,
    val devolvido: BigDecimal,
    val devolucoes: Int,
    val apropriado: BigDecimal,
    val apropriacoes: Int,
    val reclassificacoes: Int,
    val estornos: Int,
    val debito: BigDecimal,
    val credito: BigDecimal,
) {
    /** Centavos de arredondamento devolvidos a mais ficam com o cliente na ORIN: para a nota, liquido zero. */
    val liquido: BigDecimal get() = (total - devolvido).setScale(2, RoundingMode.HALF_UP)
        .let { if (CentavosDevolucao.residuo(it.negate())) BigDecimal.ZERO.setScale(2) else it }
    val fechada: Boolean get() = debito.signum() == 0 && credito.signum() == 0
    /**
     * O que a entrega ainda tem em aberto: o debito aberto na redutora, menos o credito dela que ainda nao foi conciliado.
     * O cliente deve esse valor, a nao ser que a entrega tenha voltado inteira ([devolvidaInteira]): ai so falta conciliar.
     * Total - devolvido - apropriado nao serve: contaria a devolucao sem documento base e o acerto feito a mao no SAP.
     */
    val aCobrar: BigDecimal get() = if (debito.signum() <= 0) BigDecimal.ZERO else (debito - credito).takeIf { it.signum() > 0 } ?: debito
    val devolvidaInteira: Boolean get() = devolvido.signum() > 0 && liquido.signum() <= 0

    companion object {
        fun de(row: Map<String, Any?>) = NotaIntegridade(
            inteiro(row["Nota"]), row["DocNum"].toString(), decimal(row["Total"]), decimal(row["Devolvido"]), inteiro(row["Devolucoes"]),
            decimal(row["Apropriado"]), inteiro(row["Apropriacoes"]), inteiro(row["Reclassificacoes"]), inteiro(row["Estornos"]),
            decimal(row["Debito"]), decimal(row["Credito"]))

        private fun decimal(v: Any?) = requireNotNull(v) { "Consulta de integridade sem valor" }.toString().toBigDecimal()
        private fun inteiro(v: Any?) = decimal(v).intValueExact()
    }
}

/**
 * A reapropriacao automatica do saldo de uma devolucao feita no SAP so pode rodar quando deixa o contrato integro
 * (decisao do usuario de 2026-12-22): nenhuma perna aberta, uma apropriacao por nota no valor liquido dela e
 * adiantamentos coerentes. Senao o caso fica para "Correcao de pendencias".
 *
 * Confere o contrato inteiro como ele ficaria depois dos lancamentos que o schedule ainda vai fazer: cada nota ou ja
 * esta fechada, ou esta aberta exatamente pelo que falta apropriar, e os adiantamentos livres cobrem todas as abertas.
 */
@Service
class IntegridadeContratoVendaFutura(
    private val odbc: OdbcClient,
    private val adiantamentos: AdiantamentoContratoService,
    @Value("\${venda-futura.conta-controle:}") private val contaControle: String,
    @Value("\${venda-futura.spread-maximo:1.00}") private val spreadMaximo: BigDecimal,
) {
    /** Vazio = os lancamentos planejados deixam o contrato integro. [naLista] = nota da Correcao de pendencias. */
    fun problemas(contrato: Int, nota: Int, naLista: (Int) -> Boolean): List<String> {
        return avaliar(notas(contrato), adiantamentos.classificar(contrato), nota, spreadMaximo, naLista)
    }

    /**
     * Entregas com valor em aberto ([NotaIntegridade.aCobrar]). A nota fechada nao diz isso: a reclassificacao (VFET) concilia a nota e a fecha em
     * minutos, e a divida fica na conta redutora ate a apropriacao. A nota ainda sem VFET esta aberta no SAP.
     */
    fun entregasACobrar(contrato: Int): List<NotaIntegridade> = notas(contrato).filter { it.aCobrar.signum() > 0 }

    private fun notas(contrato: Int): List<NotaIntegridade> = consultar(contrato) { sql, params -> odbc.consultar(sql, params, 1000) }.map { NotaIntegridade.de(it) }

    /** As notas de varios contratos de uma vez, em ate [segundos]; contrato sem entrega ativa nao aparece. */
    fun notasPorContrato(contratos: Collection<Int>, segundos: Int): Map<Int, List<NotaIntegridade>> = if (contratos.isEmpty()) emptyMap() else
        consultar(contratos.toList()) { sql, params -> odbc.consultarAte(segundos, sql, params, 10_000) }.groupBy({ it["Contrato"].toString().toBigDecimal().intValueExact() }) { NotaIntegridade.de(it) }

    private fun consultar(contrato: Any, ler: (String, Map<String, Any?>) -> QueryResponse): List<Map<String, Any?>> {
        check(contaControle.isNotBlank()) { "venda-futura.conta-controle não configurada" }
        return ler(SqlResource.carregar("odbc/integridade-contrato-venda-futura.sql"),
            mapOf("contrato" to contrato, "conta" to contaControle)).rows
    }

    companion object {
        /** [spreadMaximo]: a baixa com spread apropria ate esse valor a menos que a nota; nao e falta de integridade. */
        internal fun avaliar(notas: List<NotaIntegridade>, adiantamentos: List<AdiantamentoContrato>, nota: Int, spreadMaximo: BigDecimal,
                             naLista: (Int) -> Boolean): List<String> {
            val problemas = mutableListOf<String>()
            if (notas.none { it.docEntry == nota }) problemas += "a nota não está entre as entregas ativas do contrato"
            var pendente = BigDecimal.ZERO
            notas.forEach { n ->
                val nf = "NF ${n.docNum}"
                val falta = n.liquido - n.apropriado
                when {
                    n.liquido.signum() < 0 -> problemas += "$nf devolvida acima do total"
                    n.reclassificacoes != 1 -> problemas += "$nf com ${n.reclassificacoes} reclassificações ativas"
                    n.estornos != n.devolucoes -> problemas += "$nf com ${n.devolucoes} devoluções e ${n.estornos} estornos (VFDV)"
                    n.apropriacoes > 1 -> problemas += "$nf apropriada ${n.apropriacoes} vezes"
                    n.fechada -> if (falta.signum() < 0 || falta > spreadMaximo)
                        problemas += "$nf apropriada em ${n.apropriado.emReais()} para um líquido de ${n.liquido.emReais()}"
                    (n.debito - n.credito).compareTo(falta) != 0 ->
                        problemas += "$nf com partidas em aberto que não fecham com o saldo dela"
                    n.docEntry != nota && naLista(n.docEntry) -> problemas += "$nf aguarda a Correção de pendências"
                    n.apropriacoes == 0 -> pendente += falta
                }
            }
            val desfeitos = setOf(ClasseAdiantamento.CANCELADO, ClasseAdiantamento.DEVOLVIDO)
            adiantamentos.forEach { a ->
                if (a.Apropriado.signum() > 0 && a.classe() in desfeitos)
                    problemas += "adiantamento ${a.DocNum} cancelado ou devolvido com valor apropriado"
                else if (a.Apropriado > a.DocTotal)
                    problemas += "adiantamento ${a.DocNum} apropriado acima do valor dele"
            }
            val sacado = adiantamentos.fold(BigDecimal.ZERO) { s, a -> s + a.Apropriado }
            val apropriado = notas.fold(BigDecimal.ZERO) { s, n -> s + n.apropriado }
            if (sacado.compareTo(apropriado) != 0)
                problemas += "adiantamentos do contrato sacados em ${sacado.emReais()} e notas apropriadas em ${apropriado.emReais()}"
            val livre = adiantamentos.filter { it.classe() !in desfeitos && it.DocStatus == "C" }
                .fold(BigDecimal.ZERO) { s, a -> s + (a.DocTotal - a.Apropriado) }
            if (pendente > livre)
                problemas += "adiantamentos livres de ${livre.max(BigDecimal.ZERO).emReais()} não cobrem ${pendente.emReais()} a apropriar"
            return problemas
        }
    }
}
