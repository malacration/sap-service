package br.andrew.sap.services.comercial

import JournalEntry
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.comercial.DebOrCredt
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.adiantamento.ApropriacaoAdiantamento
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.lancamentoPerdaCentavos
import br.andrew.sap.services.comercial.devolucao.v2.PartidaRedutora
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
class BaixaSpreadResultado(
    val DocEntryApropriado: Int?,
    val DocNumApropriado: String?,
    val Diferenca: BigDecimal,
    val JdtNumAjuste: Int?,
    // so para o historico do contrato (o front nao usa)
    val ContratoDocEntry: Int? = null,
    val NotaDocNum: String? = null,
)

/**
 * Item de preview da aba "Pendentes de Baixa": uma entrega já reclassificada (VFET) mas ainda não
 * conciliada (nunca virou VFEC), com a diferença que ApropriacaoAdiantamento calcularia hoje contra
 * os adiantamentos disponíveis — antes de o usuário decidir o spread e confirmar.
 */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
class EntregaPendenteBaixa(
    val DocEntry: Int?,
    val DocNum: String?,
    val ValorNota: BigDecimal,
    val ValorAplicavel: BigDecimal,
    val Diferenca: BigDecimal,
    val TemAdiantamento: Boolean
)

internal object SaldoEntregaAposDevolucoes {
    fun calcular(totalNota: BigDecimal, totalDevolvido: BigDecimal): BigDecimal {
        val total = totalNota.setScale(2, RoundingMode.HALF_UP)
        val devolvido = totalDevolvido.setScale(2, RoundingMode.HALF_UP)
        val restante = (total - devolvido).setScale(2, RoundingMode.HALF_UP)
        require(restante.signum() >= 0) { "As devoluções passam do total da nota; confira no SAP" }
        return restante
    }
}

private sealed class VfetLookup {
    data class Encontrado(val journal: JournalEntry) : VfetLookup()
    object JaConciliada : VfetLookup()
    object NaoEncontrada : VfetLookup()
    object Ambigua : VfetLookup()
}

/**
 * Baixa manual de uma entrega de venda futura já reclassificada (VFET) mas cujo total ficou alguns
 * centavos acima dos adiantamentos disponíveis (erro de arredondamento de impostos no faturamento) —
 * caso em que ApropriacaoAdiantamento.get() nunca fecha exatamente e a reclassificação fica presa
 * para sempre (nunca vira VFEC). Aceita uma tolerância (spread) em R$ e lança a diferença, quando
 * existir, na conta de perda configurada. Ver plano em `venda-futura`.
 */
@Service
class BaixaSpreadVendaFuturaService(
    val invoiceService: InvoiceService,
    val journalEntriesService: JournalEntriesService,
    val adiantamentoService: DownPaymentService,
    val apropriacaoVendaFuturaService: ApropriacaoVendaFuturaService,
    val odbc: OdbcClient,
    val apropriacaoDevolucaoService: ApropriacaoDevolucaoService,
    val contratos: ContratoVendaFuturaService,
    val trava: TravaContratoVendaFutura,
    @Value("\${venda-futura.conta-controle:}") val contaControle: String,
    @Value("\${venda-futura.conta-perda-spread:}") val contaPerdaSpread: String,
    /**
     * Limite de quem baixa, so para o que os adiantamentos nao cobrem da nota (o cliente pagou menos). Sobra do cliente nao e baixada:
     * fica no adiantamento (decisao do usuario de 2026-12-28). A propriedade so diminui o [TETO]. `spread-maximo` e a tolerancia
     * das conferencias.
     */
    @Value("\${venda-futura.spread-baixa-maximo:1.00}") spreadConfigurado: BigDecimal
) {
    val spreadMaximo: BigDecimal = spreadConfigurado.min(TETO)
    private val logger = LoggerFactory.getLogger(BaixaSpreadVendaFuturaService::class.java)

    fun listarPendentes(docEntryContrato: Int): List<EntregaPendenteBaixa> {
        val filter = Filter(
            Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL),
            Predicate("U_venda_futura", docEntryContrato, Condicao.EQUAL),
            Predicate("DownPaymentAmountSC", 0, Condicao.EQUAL),
        )
        val notas = invoiceService.getAll(Invoice::class.java, filter)
            .filter { it.DocumentLines.none { line -> line.BaseType == 203 } }
        val estornadas = estornadas(notas)
        val divergentes = if (notas.isEmpty()) emptyMap() else CodigoReclassificacao.divergentes(odbc)
        return notas.mapNotNull { avaliarPendencia(it, estornadas, divergentes) }
    }

    private fun avaliarPendencia(invoice: Invoice, estornadas: Set<Int>, divergentes: Map<Int, CodigoDivergente>): EntregaPendenteBaixa? {
        val lookup = buscarVfet(invoice, estornadas, divergentes)
        if (lookup !is VfetLookup.Encontrado)
            return null

        val valorNota = valorRestante(invoice)
        if (valorNota.signum() <= 0) return null
        val adiantamentos = adiantamentoService.adiantamentosAbertos(invoice)
        val resultado = ApropriacaoAdiantamento(invoice, adiantamentos, valorNecessario = valorNota).calcular()

        return EntregaPendenteBaixa(
            invoice.docEntry, invoice.docNum,
            valorNota, valorNota.subtract(resultado.diferenca), resultado.diferenca,
            resultado.downPayments.isNotEmpty()
        )
    }

    fun baixarComSpread(docEntry: Int, spread: BigDecimal, usuario: String): BaixaSpreadResultado =
        baixarComSpread(docEntry, spread, usuario) {}

    /**
     * [permitido] recusa pelo contrato da nota, ja sob a trava: a tela do contrato nao baixa o que espera a decisao de uma pessoa. A
     * Correcao de pendencias tem as conferencias dela.
     */
    fun baixarComSpread(docEntry: Int, spread: BigDecimal, usuario: String, permitido: (Int) -> Unit): BaixaSpreadResultado {
        val inicial = invoiceService.getById(docEntry).tryGetValue<Invoice>()
        val contrato = inicial.U_venda_futura?.takeIf { it > 0 }
            ?: throw Exception("A nota ${inicial.docNum} não pertence a um contrato de venda futura")
        return trava.executar(contrato) { verificar ->
            val atual = invoiceService.getById(docEntry).tryGetValue<Invoice>()
            check(atual.U_venda_futura == contrato) { "O contrato da nota mudou; atualize a operação" }
            permitido(contrato)
            baixarComSpreadSobTrava(atual, spread, usuario, verificar)
        }
    }

    private fun baixarComSpreadSobTrava(invoice: Invoice, spread: BigDecimal, usuario: String, verificar: () -> Unit): BaixaSpreadResultado {
        if (contaControle.isBlank() || contaPerdaSpread.isBlank())
            throw Exception("Configuração de venda-futura (conta-controle/conta-perda-spread) ausente neste ambiente")
        if (spread.signum() <= 0 || spread.compareTo(spreadMaximo) > 0)
            throw Exception("Spread deve ser maior que zero e no máximo ${spreadMaximo.emReais()}")

        if ((invoice.U_venda_futura ?: 0) <= 0)
            throw Exception("A nota ${invoice.docNum} não pertence a um contrato de venda futura")
        if (invoice.Cancelled == Cancelled.tYES)
            throw Exception("A nota ${invoice.docNum} está cancelada")

        val journalReclassificado = when (val lookup = buscarVfet(invoice, estornadas(listOf(invoice)), CodigoReclassificacao.divergentes(odbc))) {
            is VfetLookup.Encontrado -> lookup.journal
            VfetLookup.JaConciliada -> throw Exception("A nota ${invoice.docNum} já está conciliada")
            VfetLookup.NaoEncontrada -> throw Exception("A nota ${invoice.docNum} ainda não possui reclassificação (VFET) para ser baixada")
            VfetLookup.Ambigua -> throw Exception("Mais de uma reclassificação (VFET) encontrada para a nota ${invoice.docNum}; resolva manualmente")
        }

        val partidas = apropriacaoDevolucaoService.partidasRedutora(
            invoice.docEntry ?: throw IllegalStateException("Nota sem DocEntry"),
            journalReclassificado.JdtNum ?: throw IllegalStateException("VFET sem TransId"))
        // Perda lancada por uma baixa anterior que nao terminou, inclusive de versao antiga. A consulta ja exige filial,
        // cliente e conta da nota e ignora lancamento estornado.
        val ajustes = partidas.filter { it.origem == "SPREAD" }
        verificar()
        apropriacaoVendaFuturaService.retomar(invoice, journalReclassificado)?.let { apropriado ->
            return BaixaSpreadResultado(apropriado.docEntry, apropriado.docNum,
                ajustes.fold(BigDecimal.ZERO) { total, it -> total + it.credito }, ajustes.firstOrNull()?.transId,
                invoice.U_venda_futura, invoice.docNum)
        }

        val adiantamentos = adiantamentoService.adiantamentosAbertos(invoice)
        if (adiantamentos.isEmpty())
            throw Exception("Não há adiantamento disponível para apropriar contra a nota ${invoice.docNum}")

        val valorRestante = valorRestante(invoice)
        if (valorRestante.signum() <= 0)
            throw Exception("A nota ${invoice.docNum} foi totalmente devolvida")
        val resultado = ApropriacaoAdiantamento(invoice, adiantamentos, valorNecessario = valorRestante).calcular()
        if (resultado.downPayments.isEmpty())
            throw Exception("Não há adiantamento aplicável à nota ${invoice.docNum}")
        if (resultado.diferenca.compareTo(spread) > 0)
            throw Exception("Diferença de ${resultado.diferenca.emReais()} entre os adiantamentos disponíveis e o total da nota é maior que o spread informado (${spread.emReais()})")

        if (resultado.diferenca > LIMITE_SEM_DESCONTO && !clientePagouAMenos(invoice, resultado.diferenca))
            throw Exception("Diferença de ${resultado.diferenca.emReais()} na nota ${invoice.docNum}: acima de ${LIMITE_SEM_DESCONTO.emReais()} " +
                "a baixa só vale quando o cliente pagou menos que o contrato")

        // Antes de gravar: o que esta em aberto na redutora tem de fechar com a apropriacao, senao a conciliacao seria recusada
        conferirRedutora(invoice, partidas, valorRestante)
        val anterior = ajustes.singleOrNull()
        if (ajustes.isNotEmpty() && (anterior == null || anterior.credito.compareTo(resultado.diferenca) != 0))
            throw Exception("Já existe ajuste de spread em aberto (${ajustes.joinToString { it.transId.toString() }}) para a nota " +
                "${invoice.docNum} com valor diferente de ${resultado.diferenca.emReais()}; estorne no SAP")
        val ajuste = if (anterior != null || resultado.diferenca.signum() == 0) null
            else montarAjuste(invoice, resultado.diferenca, spread, usuario)

        verificar()
        val apropriado = apropriacaoVendaFuturaService.conciliar(
            invoice,
            journalReclassificado,
            resultado.downPayments,
            ajuste = ajuste,
            notaAdicionalMemo = "Baixa manual com spread R$ $spread por $usuario"
        )

        return BaixaSpreadResultado(apropriado.docEntry, apropriado.docNum, resultado.diferenca,
            anterior?.transId ?: ajuste?.let { numeroDoAjuste(invoice, it) }, invoice.U_venda_futura, invoice.docNum)
    }

    /**
     * O cliente pagou menos que o contrato: os adiantamentos que valem somam menos que o total dele, e o que falta sao so centavos
     * (falta grande e titulo ainda a emitir). O total e o mesmo da emissao dos titulos, ja arredondado: arredondar so a diferenca
     * daria um centavo a mais. Lido do SAP, nunca do pedido da tela; sem leitura, vale o limite menor.
     */
    private fun clientePagouAMenos(invoice: Invoice, diferenca: BigDecimal): Boolean = try {
        val idContrato = invoice.U_venda_futura ?: throw IllegalStateException("Nota sem contrato")
        val adiantado = odbc.consultar(SqlResource.carregar("odbc/contrato-total-adiantado.sql"), mapOf("contrato" to idContrato), 2).rows
            .single()["Adiantado"].toString().toBigDecimal().setScale(2, RoundingMode.HALF_UP)
        val falta = contratos.getById(idContrato).tryGetValue<Contrato>().total() - adiantado
        falta >= diferenca && falta <= spreadMaximo
    } catch (e: Exception) {
        logger.warn("Baixa da NF {}: nao foi possivel ler quanto falta pagar do contrato", invoice.docNum, e)
        false
    }

    private companion object {
        /** O mesmo limite da tela e dos manuais. */
        val TETO = BigDecimal("1.00")
        val LIMITE_SEM_DESCONTO = BigDecimal("0.10")
    }

    private fun montarAjuste(invoice: Invoice, diferenca: BigDecimal, spread: BigDecimal, usuario: String): JournalEntry =
        lancamentoPerdaCentavos(invoice, diferenca, contaPerdaSpread, contaControle,
            "Ajuste de spread na baixa manual da venda futura. NF Num ${invoice.docNum} | Cont ${invoice.U_venda_futura} | Spread R$ $spread | por $usuario")

    /** So para mostrar na resposta: a baixa ja terminou, entao falha aqui nao pode virar erro. */
    private fun numeroDoAjuste(invoice: Invoice, ajuste: JournalEntry): Int? = try {
        odbc.consultar(SqlResource.carregar("odbc/lancamento-ativo-por-memo.sql"), mapOf(
            "referencia" to invoice.docNum, "codigo" to TransactionCodeTypes.AROU.toString(), "memo" to ajuste.memo,
            "filial" to invoice.getBPL_IDAssignedToInvoice().toInt()), 10).rows
            .lastOrNull()?.get("TransId")?.toString()?.toBigDecimal()?.intValueExact()
    } catch (e: Exception) {
        logger.warn("Baixa da NF {} concluida, mas o numero do ajuste nao foi lido", invoice.docNum, e)
        null
    }

    /** VFET/VFEC que nao valem mais. O lancamento do Service Layer nao diz que foi estornado. */
    private fun estornadas(notas: List<Invoice>): Set<Int> {
        val referencias = notas.mapNotNull { it.docNum }.distinct()
        if (referencias.isEmpty()) return emptySet()
        return odbc.consultar(SqlResource.carregar("odbc/reclassificacoes-estornadas.sql"), mapOf("referencias" to referencias), 5000).rows
            .map { it["TransId"].toString().toBigDecimal().intValueExact() }.toSet()
    }

    private fun buscarVfet(invoice: Invoice, estornadas: Set<Int>, divergentes: Map<Int, CodigoDivergente>): VfetLookup {
        fun codigo(j: JournalEntry) = divergentes[j.JdtNum]?.codigo ?: j.TransactionCode
        val filial = invoice.getBPL_IDAssignedToInvoice().toIntOrNull() ?: return VfetLookup.NaoEncontrada
        val candidatos = journalEntriesService.getAll(
            JournalEntry::class.java,
            Filter(Predicate("Reference", invoice.docNum ?: "", Condicao.EQUAL))
        ).filter { it.JdtNum !in estornadas && it.getFilial() == filial } // o DocNum se repete entre filiais
        if (candidatos.any { codigo(it) == TransactionCodeTypes.VFEC.toString() })
            return VfetLookup.JaConciliada

        val vfetCandidatos = candidatos.filter {
            codigo(it) == TransactionCodeTypes.VFET.toString()
        }
        return when {
            vfetCandidatos.isEmpty() -> VfetLookup.NaoEncontrada
            vfetCandidatos.size == 1 -> VfetLookup.Encontrado(vfetCandidatos.first())
            else -> {
                val valorNota = BigDecimal(invoice.DocTotal ?: "0").setScale(2, RoundingMode.HALF_UP)
                val exato = vfetCandidatos.firstOrNull { candidato ->
                    val total = candidato.getReconciliationRows(DebOrCredt.Debit).sumOf { it.reconcileAmount() }
                    BigDecimal.valueOf(total).compareTo(valorNota) == 0
                }
                exato?.let { VfetLookup.Encontrado(it) } ?: VfetLookup.Ambigua
            }
        }
    }

    /** Returned goods no longer consume advances or count toward a manual spread. */
    private fun valorRestante(invoice: Invoice): BigDecimal {
        val docEntry = invoice.docEntry ?: throw IllegalStateException("Nota sem DocEntry")
        val total = BigDecimal(invoice.DocTotal ?: throw IllegalStateException("Nota ${invoice.docNum} sem total"))
            .setScale(2, RoundingMode.HALF_UP)
        val rows = odbc.consultar(SqlResource.carregar("odbc/devolucao-entrega-total-devolvido.sql"),
            mapOf("nota" to docEntry), 1).rows
        require(rows.size == 1) { "Não foi possível calcular o saldo da nota ${invoice.docNum} após devoluções" }
        val devolvido = rows.single()["Devolvido"]?.toString()?.toBigDecimal() ?: BigDecimal.ZERO
        return SaldoEntregaAposDevolucoes.calcular(total, devolvido)
    }

    /** Em aberto so podem estar o VFET pelo total da nota, os VFDV pelo total devolvido e o ajuste de uma baixa anterior. */
    private fun conferirRedutora(invoice: Invoice, partidas: List<PartidaRedutora>, valorRestante: BigDecimal) {
        val totalNota = BigDecimal(invoice.DocTotal ?: throw IllegalStateException("Nota ${invoice.docNum} sem total"))
            .setScale(2, RoundingMode.HALF_UP)
        require(partidas.all { partida ->
            when (partida.origem) {
                "VFET" -> partida.debito.signum() > 0 && partida.credito.signum() == 0
                "VFDV", "SPREAD" -> partida.credito.signum() > 0 && partida.debito.signum() == 0
                else -> false
            }
        }) { "Partidas inesperadas na conta redutora da nota ${invoice.docNum}; confira no SAP" }
        fun soma(origem: String) = partidas.filter { it.origem == origem }
            .fold(BigDecimal.ZERO) { total, it -> total + it.debito + it.credito }
        require(soma("VFET").compareTo(totalNota) == 0 && soma("VFDV").compareTo(totalNota - valorRestante) == 0) {
            "As partidas VFET/VFDV da nota ${invoice.docNum} não fecham com o saldo devolvido; confira no SAP"
        }
    }
}
