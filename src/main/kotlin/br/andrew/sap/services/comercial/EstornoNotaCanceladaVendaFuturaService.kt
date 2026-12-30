package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap

data class ReclassificacaoNotaCancelada(val nota: Int, val docNum: Int, val contrato: Int, val transId: Int, val valor: java.math.BigDecimal,
                                       val data: LocalDate)

/**
 * NF de entrega de venda futura cancelada no SAP deixa o VFET ativo: o debito fica aberto no cliente
 * (ClickUp 17tvzmv0zy6, "Sem pernas soltas"). Estorna esse VFET com o Cancel nativo do lancamento, que
 * preenche StornoToTr e faz todas as consultas de reclassificacao ativa enxergarem o estorno.
 *
 * O Cancel lanca na data do original (= data da NF, como o proprio cancelamento da NF); periodo fechado
 * faz o SAP recusar e o caso fica no log para a contabilidade. VFEC/reconciliado fica com a Sanitizacao.
 *
 * So estorna lancamento de venda-futura.estorno-reclassificacao.desde (AAAA-MM-DD, escolhida pela contabilidade) em diante: a
 * primeira execucao pegaria notas antigas, em meses em fechamento. Vazia ou invalida = nao estorna nada. O que fica de fora vai
 * para o log uma vez.
 */
@Service
class EstornoNotaCanceladaVendaFuturaService(
    private val journals: JournalEntriesService,
    private val odbc: OdbcClient,
    private val trava: TravaContratoVendaFutura,
    @Value("\${venda-futura.estorno-reclassificacao.desde:}") desde: String = "",
) {
    @Autowired(required = false)
    var historico: HistoricoContratoService? = null

    private val logger = LoggerFactory.getLogger(EstornoNotaCanceladaVendaFuturaService::class.java)

    private val desde: LocalDate? = desde.trim().ifEmpty { null }?.let {
        try { LocalDate.parse(it) } catch (e: DateTimeParseException) {
            logger.error("venda-futura.estorno-reclassificacao.desde invalida ({}): use AAAA-MM-DD. Nenhuma reclassificacao de nota cancelada sera estornada", it)
            null
        }
    }
    private val avisados = ConcurrentHashMap.newKeySet<Int>()

    fun pendentes(filiais: List<Int>): List<ReclassificacaoNotaCancelada> =
        odbc.consultar(SqlResource.carregar("odbc/reclassificacao-nota-cancelada.sql"), mapOf("filiais" to filiais), 500).rows.map {
            ReclassificacaoNotaCancelada(inteiro(it["DocEntry"]), inteiro(it["DocNum"]), inteiro(it["Contrato"]),
                inteiro(it["TransId"]), it["Valor"]?.toString()?.toBigDecimal() ?: java.math.BigDecimal.ZERO,
                LocalDate.parse(it["Data"].toString().take(10)))
        }

    /**
     * Uma nota por vez: falha numa (periodo fechado, outra instancia ja estornou) nao impede as outras.
     * [pularContrato] = contrato da "Correcao de pendencias"; falha ao consultar a lista interrompe tudo, sem estornar.
     */
    fun estornarPendentes(filiais: List<Int>, pularContrato: (Int) -> Boolean): List<ReclassificacaoNotaCancelada> =
        pendentes(filiais).filterNot { pularContrato(it.contrato) }.filter(::dentroDoPrazo).filter {
        try {
            trava.executar(it.contrato) { verificar ->
                // a lista foi lida antes da trava: outra operacao pode ter apropriado ou conciliado o lancamento
                check(pendentes(filiais).any { atual -> atual.transId == it.transId }) { "A reclassificacao mudou desde a consulta" }
                verificar()
                journals.cancel(it.transId.toString())
            }
            logger.info("VFET {} estornado: NF {} do contrato [{}] foi cancelada", it.transId, it.docNum, it.contrato)
            historico?.registrar(it.contrato, TipoEventoContrato.RECLASSIFICACAO_ESTORNADA, DocumentoEvento("OJDT", it.transId),
                valor = it.valor, detalhe = "NF ${it.docNum} cancelada")
            true
        } catch (e: ContratoOcupadoException) {
            logger.info("VFET {} da NF cancelada {}: contrato [{}] em uso; fica para a proxima execucao", it.transId, it.docNum, it.contrato)
            false
        } catch (e: Exception) {
            logger.error("Nao foi possivel estornar o VFET ${it.transId} da NF cancelada ${it.docNum} do contrato [${it.contrato}]", e)
            false
        }
    }

    private fun dentroDoPrazo(it: ReclassificacaoNotaCancelada): Boolean {
        if (desde != null && it.data >= desde) return true
        if (avisados.add(it.transId))
            logger.warn("VFET {} de {} (R$ {}) NAO estornado: NF {} do contrato [{}] foi cancelada, mas {}", it.transId, it.data, it.valor, it.docNum, it.contrato,
                if (desde == null) "venda-futura.estorno-reclassificacao.desde nao esta definida" else "o lancamento e anterior a $desde")
        return false
    }

    private fun inteiro(v: Any?) = v.toString().toBigDecimal().intValueExact()
}
