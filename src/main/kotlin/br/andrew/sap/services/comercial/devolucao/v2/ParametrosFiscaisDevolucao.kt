package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.services.comercial.emReais
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

interface ParametrosFiscaisDevolucao {
    fun resolver(nota: Invoice, linhas: List<DocumentLines>): ParametrosFiscais
}

/**
 * Fiscal parameters of the ORIN, from the evidence in .tasks/2026-12-21-vf-devolucao-fiscal-resolver.result.md
 * (every VF delivery return in production plus HMG probes).
 *
 * SAP derives CFOP (OSTC.CfopIn), usage, tax code, CSTs, taxes, sequence and model from the base line: those are only
 * checked and shown here, never sent. What SAP does not copy is resolved here and sent by the orchestrator.
 * Any combination without evidence is blocked with FISCAL_PENDENTE.
 *
 * [fiscalValidado] stays false until the fiscal team answers the open questions: the preview then shows the resolved
 * parameters, and the return stays blocked.
 */
@Component
class ParametrosFiscaisDevolucaoSap(
    private val odbc: OdbcClient,
    @Value("\${venda-futura.devolucao.fiscal-validado:false}") private val fiscalValidado: Boolean,
) : ParametrosFiscaisDevolucao {

    private val logger = LoggerFactory.getLogger(ParametrosFiscaisDevolucaoSap::class.java)

    companion object {
        /** U_TX_NatOp of 63/63 production returns, whatever the CFOP. The TN refuses a model 39 ORIN without it. */
        const val NATUREZA_OPERACAO = "DEVOLUÇÃO DE VENDA DE PRODUÇÃO DO ESTABELECIMENTO"
        private const val UTILIZACAO = 9
        private const val MODELO_NFE = "39"
        private const val DESPESA_FRETE = 1
        /** Older deliveries used manual/locked sequences and SAP refused the HMG returns based on them. */
        private const val PRIMEIRA_DATA = "2026-01-01"
        private const val LIMITE = 10000
        private val TOLERANCIA = BigDecimal("0.01")
        private val FILIAIS = setOf(2, 4, 11)
        /** Warehouse the TN requires on branch 2 returns (7/7 in production); the others keep the invoice warehouse. */
        internal val DEPOSITO_DEVOLUCAO = mapOf(2 to "500.05")

        private data class Regra(val filial: Int, val cfop: String, val imposto: String)
        /** Return CFOP by branch, invoice CFOP and tax code. 6101 has only non-VF production returns plus an HMG proof. */
        private val CFOP_DEVOLUCAO = mapOf(
            Regra(2, "5101", "5101-025") to "1201",
            Regra(2, "6101", "6101-001") to "2201",
            Regra(4, "5102", "5101-007") to "1202",
            Regra(4, "5109", "5109-004") to "1203",
            Regra(4, "6102", "6102-006") to "2202",
            Regra(11, "5102", "5101-021") to "1202",
        )
    }

    private data class LinhaNota(
        val numero: Int, val quantidade: BigDecimal, val utilizacao: Int?, val imposto: String?, val cfop: String?,
        val cfopEntrada: String?, val negociado: BigDecimal?, val precoBase: BigDecimal?,
    )

    private data class DespesaNota(val linha: Int, val grupo: Int, val codigo: Int, val valor: BigDecimal)

    /** Reason to refuse, in the text the user reads. */
    private class SemEvidencia(mensagem: String) : Exception(mensagem)

    /** [linhas] = ORIN lines of the selection; empty (preview without selection) checks the whole invoice. */
    override fun resolver(nota: Invoice, linhas: List<DocumentLines>): ParametrosFiscais {
        val resolvido = try {
            calcular(nota, linhas)
        } catch (e: SemEvidencia) {
            return pendente(e.message!!)
        } catch (e: Exception) {
            logger.warn("Parametros fiscais da devolucao da NF {} nao resolvidos", nota.docNum, e)
            return pendente("Não foi possível conferir os dados fiscais da nota no SAP; tente novamente.")
        }
        if (fiscalValidado) return resolvido
        return resolvido.copy(status = "PENDENTE", bloqueios = listOf(bloqueio(
            "Os parâmetros fiscais da devolução ainda não foram validados pela equipe fiscal.")))
    }

    private fun bloqueio(mensagem: String) = Bloqueio("FISCAL_PENDENTE", mensagem)
    private fun pendente(mensagem: String) = ParametrosFiscais("PENDENTE", bloqueios = listOf(bloqueio(mensagem)))
    private fun recusar(mensagem: String): Nothing = throw SemEvidencia("$mensagem Faça a devolução no SAP.")

    private fun calcular(nota: Invoice, selecao: List<DocumentLines>): ParametrosFiscais {
        val docEntry = nota.docEntry!!
        val rows = consultar("devolucao-v2-fiscal-linhas", mapOf("nota" to docEntry))
        check(rows.isNotEmpty()) { "nota sem linhas" }
        val cabecalho = rows.first()
        val filial = cabecalho.texto("BPLId")!!.toInt()
        if (filial !in FILIAIS) recusar("A devolução pelo portal não foi validada para a filial $filial.")
        val modelo = cabecalho.texto("Model")
        if (modelo != MODELO_NFE) recusar("A nota não é NF-e (modelo ${modelo ?: "vazio"} no SAP).")
        val data = cabecalho.texto("DocDate")!!.take(10)
        if (data < PRIMEIRA_DATA) recusar("A nota é anterior a 2026 e a devolução pelo portal não foi validada para ela.")

        val daNota = rows.map {
            LinhaNota(it.texto("LineNum")!!.toInt(), it.valor("Quantity")!!, it.texto("Usage")?.toInt(), it.texto("TaxCode"),
                it.texto("CFOPCode"), it.texto("CfopIn"), it.valor("U_preco_negociado"), it.valor("U_preco_base"))
        }.associateBy { it.numero }
        check(daNota.size == rows.size) { "linhas repetidas" }
        val quantidades = selecao.associate { it.BaseLine!! to it.Quantity.toBigDecimal() }
        check(quantidades.size == selecao.size) { "linha da nota repetida na seleção" }
        val conferidas = if (selecao.isEmpty()) daNota.values.toList()
            else quantidades.keys.map { checkNotNull(daNota[it]) { "linha $it fora da nota" } }

        val fretes = RateioFrete(docEntry, daNota.values, quantidades)
        val linhas = conferidas.sortedBy { it.numero }.map { linha ->
            if (linha.utilizacao != UTILIZACAO)
                recusar("A utilização ${linha.utilizacao ?: "vazia"} da linha ${linha.numero} não foi validada para devolução.")
            val esperado = CFOP_DEVOLUCAO[Regra(filial, linha.cfop.orEmpty(), linha.imposto.orEmpty())]
                ?: recusar("O CFOP ${linha.cfop ?: "vazio"} com o código de imposto ${linha.imposto ?: "vazio"} da linha " +
                    "${linha.numero} não foi validado para devolução na filial $filial.")
            if (linha.cfopEntrada != esperado)
                recusar("O código de imposto ${linha.imposto} gera CFOP ${linha.cfopEntrada ?: "vazio"} na devolução, e o validado é $esperado.")
            LinhaFiscalDevolucao(linha.numero, linha.utilizacao, linha.cfopEntrada, positivo(linha.negociado),
                positivo(linha.precoBase), DEPOSITO_DEVOLUCAO[filial], fretes.daLinha(linha))
        }

        val sequencias = consultar("devolucao-v2-fiscal-sequencia", mapOf("filial" to filial)).distinct()
        if (sequencias.size != 1)
            recusar("A filial $filial tem ${sequencias.size} sequências padrão de NF-e para devolução; era esperada uma.")
        val frete = fretes.doCabecalho()
        return ParametrosFiscais("PRONTO", sequencias.single().texto("SeqCode")!!.toInt(),
            sequencias.single().texto("SeriesStr")?.toInt(), MODELO_NFE, linhas,
            naturezaOperacao = NATUREZA_OPERACAO, notaReferenciada = docEntry, frete = frete,
            anexo = cabecalho.texto("AtcEntry")?.toInt()?.takeIf { it > 0 })
    }

    /**
     * Freight of this return. The only source is the invoice being returned: its header freight (INV3) and its line
     * freight (INV2). The contract freight is never read: a later exchange changes it, and the return must give back what
     * that delivery charged.
     *
     * Each return takes the rounded cumulative freight less what was already returned, so the partial returns add up to
     * the invoice freight and never exceed it; that moves a return by at most the 0.01 the SAP validation tolerates.
     */
    private inner class RateioFrete(private val nota: Int, private val daNota: Collection<LinhaNota>,
                                    private val quantidades: Map<Int, BigDecimal>) {
        private val devolvidas: Map<Int, BigDecimal> by lazy {
            consultar("devolucao-v2-fiscal-devolvido", mapOf("nota" to nota))
                .associate { it.texto("BaseLine")!!.toInt() to it.valor("Devolvido")!! }
        }
        private fun acumulada(linha: LinhaNota) =
            (devolvidas[linha.numero] ?: BigDecimal.ZERO) + (quantidades[linha.numero] ?: BigDecimal.ZERO)
        private fun completa(linha: LinhaNota) = acumulada(linha).compareTo(linha.quantidade) == 0

        /** Share of [total] for [parte] of [base], given what earlier returns took ([anterior]). */
        private fun parcela(total: BigDecimal, anterior: BigDecimal, parte: BigDecimal, acumulado: BigDecimal,
                            base: BigDecimal, ultima: Boolean): BigDecimal {
            fun proporcional(valor: BigDecimal) = total.multiply(valor).divide(base, 2, RoundingMode.HALF_DOWN)
            val esperado = proporcional(parte)
            val ajustado = (if (ultima) total else proporcional(acumulado)) - anterior
            // a larger gap is not rounding (an earlier return with other freight): keep the plain proportion
            val parcela = (if ((ajustado - esperado).abs() <= TOLERANCIA) ajustado else esperado).min(total - anterior)
            if (esperado - parcela > TOLERANCIA)
                recusar("O frete já devolvido desta nota (${anterior.emReais()}) não deixa saldo para o " +
                    "frete proporcional desta devolução (${esperado.emReais()}).")
            return parcela.setScale(2, RoundingMode.HALF_DOWN)
        }

        /**
         * Same formula as the return freight block of SBO_SP_VALIDACAO_VENDA_FUTURA: invoice freight x returned value /
         * invoice value, at the negotiated price, rounded half down. It compares U_frete_negociado, or LineTotal without it.
         */
        fun doCabecalho(): FreteFiscalDevolucao? {
            val despesas = consultar("devolucao-v2-fiscal-despesas", mapOf("nota" to nota))
            if (despesas.isEmpty()) return null
            if (despesas.size > 1 || despesas.single().texto("ExpnsCode")?.toInt() != DESPESA_FRETE)
                recusar("A nota tem despesas adicionais além de um frete.")
            if (daNota.any { positivo(it.negociado) == null })
                recusar("A nota tem frete e linha sem preço negociado, então o SAP não calcula o frete da devolução.")
            if (quantidades.isEmpty()) return null
            fun somar(quantidade: (LinhaNota) -> BigDecimal) = daNota.fold(BigDecimal.ZERO) { soma, l ->
                soma + quantidade(l).multiply(l.negociado).setScale(2, RoundingMode.HALF_UP)
            }
            val base = somar { it.quantidade }
            check(base.signum() > 0) { "valor da nota zerado" }
            val parte = somar { quantidades[it.numero] ?: BigDecimal.ZERO }
            val acumulado = somar { acumulada(it) }
            val ultima = daNota.all { completa(it) }
            val anterior = consultar("devolucao-v2-fiscal-frete-devolvido", mapOf("nota" to nota)).single()
            val despesa = despesas.single()
            val lancado = parcela(despesa.valor("LineTotal")!!, anterior.valor("Lancado")!!, parte, acumulado, base, ultima)
            val negociado = positivo(despesa.valor("U_frete_negociado"))
                ?.let { parcela(it, anterior.valor("Negociado")!!, parte, acumulado, base, ultima) }
            if (lancado.signum() <= 0) return null
            return FreteFiscalDevolucao(DESPESA_FRETE, despesa.texto("LineNum")!!.toInt(), lancado, negociado?.takeIf { it.signum() > 0 })
        }

        private val porLinha: List<DespesaNota> by lazy {
            consultar("devolucao-v2-fiscal-despesas-linha", mapOf("nota" to nota)).map {
                DespesaNota(it.texto("LineNum")!!.toInt(), it.texto("GroupNum")!!.toInt(), it.texto("ExpnsCode")!!.toInt(), it.valor("LineTotal")!!)
            }
        }
        private val linhasDevolvidas: Map<Pair<Int, Int>, BigDecimal> by lazy {
            if (porLinha.isEmpty()) emptyMap()
            else consultar("devolucao-v2-fiscal-despesas-linha-devolvidas", mapOf("nota" to nota)).associate {
                (it.texto("BaseLine")!!.toInt() to (it.texto("BaseGroup")?.toInt() ?: -1)) to it.valor("Devolvido")!!
            }
        }

        /** Line freight is charged on the line quantity, so it returns by the returned quantity of that line. */
        fun daLinha(linha: LinhaNota): List<DespesaLinhaDevolucao> {
            val despesas = porLinha.filter { it.linha == linha.numero }
            if (despesas.isEmpty()) return emptyList()
            if (despesas.any { it.codigo != DESPESA_FRETE || it.valor.signum() <= 0 })
                recusar("A linha ${linha.numero} da nota tem despesa adicional que não é frete.")
            val grupos = despesas.map { it.grupo }
            if (linhasDevolvidas.keys.any { (numero, grupo) -> numero == linha.numero && grupo !in grupos })
                recusar("A linha ${linha.numero} já tem devolução com frete sem vínculo com o frete da nota.")
            val quantidade = quantidades[linha.numero] ?: return emptyList()
            return despesas.sortedBy { it.grupo }.map {
                DespesaLinhaDevolucao(it.codigo, it.grupo, parcela(it.valor, linhasDevolvidas[linha.numero to it.grupo] ?: BigDecimal.ZERO,
                    quantidade, acumulada(linha), linha.quantidade, completa(linha)))
            }.filter { it.valor.signum() > 0 }
        }
    }

    private fun positivo(valor: BigDecimal?) = valor?.takeIf { it.signum() > 0 }

    private fun consultar(nome: String, params: Map<String, Any?>): List<Map<String, Any?>> =
        odbc.consultar(SqlResource.carregar("odbc/$nome.sql"), params, LIMITE).let {
            check(!it.truncated) { "Consulta $nome truncada" }
            it.rows
        }

    private fun Map<String, Any?>.texto(chave: String): String? {
        check(containsKey(chave)) { "Campo ausente na consulta: $chave" }
        return this[chave]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }
    private fun Map<String, Any?>.valor(chave: String): BigDecimal? = texto(chave)?.toBigDecimal()
}
