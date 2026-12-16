package br.andrew.sap.services.comercial.diagnostico

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.math.BigDecimal

enum class ConsultaDiagnostico(val arquivo: String, val titulo: String) {
    Q1("q1-frete-por-unidade-subiu", "Versoes do contrato em que o frete por unidade subiu"),
    Q2("q2-total-diferente-dos-boletos", "Contrato aberto com total diferente dos boletos que valem"),
    Q3("q3-odpi-depois-do-primeiro", "ODPIs emitidos depois do primeiro do contrato"),
    Q4("q4-incoterms-x-frete", "Incoterms do pedido de origem x frete do contrato"),
    Q5("q5-frete-contrato-x-pedido", "Frete por unidade do contrato x do pedido de origem"),
    Q6("q6-vencimento-renovado", "Boleto residual com vencimento posterior ao do boleto vencido que substituiu"),
    Q7("q7-odpi-devolvido-vinculado", "ODPI devolvido e ainda vinculado ao contrato"),
    Q8("q8-odpi-pago-devolvido", "ODPI com pagamento que foi devolvido"),
    Q9("q9-entregue-maior-que-contratado", "Item com entrega liquida maior que a quantidade contratada");

    val recurso: String get() = "odbc/diagnostico-vf-$arquivo.sql"
}

enum class CausaDiagnostico(val descricao: String, val tratamento: String) {
    C1("Frete inflado pelo recalculo do contrato inteiro",
        "Sem pagamento: corrigir o frete pelo Service Layer, devolver o ODPI e emitir so o saldo. Com pagamento: financeiro decide entre reembolso e credito."),
    C2("Vencimento renovado para hoje + 5 sobre boleto vencido",
        "Nao reemitir so por isso. Informar a cobranca e considerar o vencimento original para inadimplencia."),
    C3("Vencimento do complementar tirado de ODPI devolvido",
        "Valor certo: manter e ajustar so o vencimento, se a cobranca pedir. Valor errado: tratar como C1."),
    C4("ODPI devolvido e ainda vinculado",
        "Zerar o U_venda_futura pelo Service Layer e confirmar a baixa no banco. Nao mexe em valor."),
    C5("UPDATE direto do frete, sem log",
        "Regravar o valor correto pelo Service Layer (passa a ter log) e conciliar os boletos pela Q2."),
    C6("ODPI com pagamento devolvido pela troca",
        "Financeiro decide (credito ou reembolso). A troca nao devolve mais ODPI com pagamento."),
    C7("Quantidade entregue removida pela troca",
        "Restaurar as linhas do contrato pelo Service Layer e recalcular os boletos pela Q2."),
    C8("Boleto substituto criado a mao sem vinculo",
        "Conferir o cliente: vincular (U_venda_futura) se o valor estiver certo; senao, devolver e emitir o saldo."),
}

data class ResultadoConsulta(val consulta: ConsultaDiagnostico, val titulo: String, val linhas: List<Map<String, Any?>>)

data class SinalCausa(val causa: CausaDiagnostico, val descricao: String, val tratamento: String,
                      val contratos: List<Int>, val evidencias: List<Map<String, Any?>>)

data class DiagnosticoVendaFutura(val contrato: Int?, val causas: List<SinalCausa>, val consultas: List<ResultadoConsulta>,
                                  val observacoes: List<String>)

/**
 * Diagnostico somente leitura das causas C1-C8 da issue do frete da troca (consultas Q1-Q9 no
 * sap-odbc). Nada aqui corrige dado: o tratamento de cada causa e manual, pelo Service Layer, e
 * esta descrito em CausaDiagnostico.tratamento.
 *
 * As consultas nao trazem nome nem documento do cliente; o CardCode so entra em join (Q6).
 */
@Service
class DiagnosticoVendaFuturaService(private val odbc: OdbcClient) {

    fun diagnosticar(contrato: Int?): DiagnosticoVendaFutura {
        require(contrato == null || contrato > 0) { "Contrato invalido: $contrato" }
        val params = mapOf("contrato" to (contrato ?: 0))
        val resultados = ConsultaDiagnostico.entries.associateWith { q ->
            odbc.consultar(SqlResource.carregar(q.recurso), params, LIMITE_LINHAS).rows
        }
        return montar(contrato, resultados)
    }

    /** T10 do plano do desconto: comissoes sem teto valido (somente leitura). */
    fun comissoesSemTetoDesconto(): List<Map<String, Any?>> =
        odbc.consultar(SqlResource.carregar("odbc/diagnostico-comissao-sem-teto-desconto.sql"), emptyMap(), LIMITE_LINHAS).rows

    /**
     * Devolucoes de entrega nao apropriadas sem a conciliacao nota + VFDV x VFET (somente leitura,
     * para conferencia do financeiro). Diferenca = nota + VFDV - VFET; zero e acerto direto.
     */
    fun devolucoesEntregaPendentes(contrato: Int?): List<Map<String, Any?>> =
        odbc.consultar(SqlResource.carregar("odbc/diagnostico-devolucao-entrega-pendente.sql"),
            mapOf("contrato" to (contrato ?: 0)), LIMITE_LINHAS).rows.map { linha ->
            val nota = linha["SaldoNota"]?.toString()?.toBigDecimal() ?: java.math.BigDecimal.ZERO
            val vfdv = linha["SaldoVfdv"]?.toString()?.toBigDecimal() ?: java.math.BigDecimal.ZERO
            val vfet = linha["SaldoVfet"]?.toString()?.toBigDecimal() ?: java.math.BigDecimal.ZERO
            linha + ("Diferenca" to nota + vfdv - vfet)
        }

    companion object {
        const val LIMITE_LINHAS = 5000

        /** Classificacao pura das linhas em causas (testavel sem sap-odbc). */
        fun montar(contrato: Int?, r: Map<ConsultaDiagnostico, List<Map<String, Any?>>>): DiagnosticoVendaFutura {
            fun linhas(q: ConsultaDiagnostico) = r[q] ?: emptyList()
            fun contratoDe(l: Map<String, Any?>) = l["Contrato"]?.toString()?.trim()?.toBigDecimalOrNull()?.toInt()
            fun contratos(ls: List<Map<String, Any?>>) = ls.mapNotNull { contratoDe(it) }.distinct().sorted()
            fun data(l: Map<String, Any?>, campo: String) = l[campo]?.toString()?.take(10)?.replace("-", "")

            val sinais = mutableListOf<SinalCausa>()
            fun sinal(causa: CausaDiagnostico, evidencias: List<Map<String, Any?>>) {
                if (evidencias.isNotEmpty())
                    sinais += SinalCausa(causa, causa.descricao, causa.tratamento, contratos(evidencias), evidencias)
            }

            val q1 = linhas(ConsultaDiagnostico.Q1)
            val comLog = contratos(q1).toSet()
            sinal(CausaDiagnostico.C1, q1 + linhas(ConsultaDiagnostico.Q3).filter { contratoDe(it) in comLog })
            sinal(CausaDiagnostico.C2, linhas(ConsultaDiagnostico.Q6))

            val devolvidos = linhas(ConsultaDiagnostico.Q7)
            sinal(CausaDiagnostico.C3, linhas(ConsultaDiagnostico.Q3).filter { odpi ->
                devolvidos.any { d -> contratoDe(d) == contratoDe(odpi) && d["DocEntry"]?.toString() != odpi["DocEntry"]?.toString() &&
                    data(d, "DocDueDate") != null && data(d, "DocDueDate") == data(odpi, "DocDueDate") }
            })
            sinal(CausaDiagnostico.C4, devolvidos)

            val q2 = linhas(ConsultaDiagnostico.Q2)
            val divergentes = contratos(q2).toSet()
            val semLog = linhas(ConsultaDiagnostico.Q5).filter { contratoDe(it) !in comLog && contratoDe(it) in divergentes }
            sinal(CausaDiagnostico.C5, semLog)
            sinal(CausaDiagnostico.C6, linhas(ConsultaDiagnostico.Q8))
            sinal(CausaDiagnostico.C7, linhas(ConsultaDiagnostico.Q9))

            val explicados = comLog + contratos(semLog)
            sinal(CausaDiagnostico.C8, q2.filter {
                contratoDe(it) !in explicados &&
                    (it["Diferenca"]?.toString()?.toBigDecimalOrNull() ?: BigDecimal.ZERO) > BigDecimal("0.01") &&
                    (it["BoletosQueValem"]?.toString()?.toBigDecimalOrNull() ?: BigDecimal.ZERO).signum() > 0
            })

            val observacoes = buildList {
                if (linhas(ConsultaDiagnostico.Q4).isNotEmpty())
                    add("Q4: ${contratos(linhas(ConsultaDiagnostico.Q4)).size} contrato(s) com Incoterms e frete inconsistentes; a troca recusa esses contratos ate a correcao.")
                if (q2.any { (it["BoletosQueValem"]?.toString()?.toBigDecimalOrNull() ?: BigDecimal.ZERO).signum() == 0 })
                    add("Q2: contrato sem boleto emitido aparece com diferenca igual ao total; nao e erro.")
                add("C8 e heuristica: confirme pelo cliente se existe ODPI avulso sem U_venda_futura antes de vincular.")
            }
            return DiagnosticoVendaFutura(contrato, sinais,
                ConsultaDiagnostico.entries.map { ResultadoConsulta(it, it.titulo, linhas(it)) }, observacoes)
        }
    }
}
