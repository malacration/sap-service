package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service

data class ReclassificacaoNotaCancelada(val nota: Int, val docNum: Int, val contrato: Int, val transId: Int, val valor: java.math.BigDecimal)

/**
 * NF de entrega de venda futura cancelada no SAP deixa o VFET ativo: o debito fica aberto no cliente
 * (ClickUp 17tvzmv0zy6, "Sem pernas soltas"). Estorna esse VFET com o Cancel nativo do lancamento, que
 * preenche StornoToTr e faz todas as consultas de reclassificacao ativa enxergarem o estorno.
 *
 * O Cancel lanca na data do original (= data da NF, como o proprio cancelamento da NF); periodo fechado
 * faz o SAP recusar e o caso fica no log para a contabilidade. VFEC/reconciliado fica com a Sanitizacao.
 */
@Service
class EstornoNotaCanceladaVendaFuturaService(
    private val journals: JournalEntriesService,
    private val odbc: OdbcClient,
) {
    @Autowired(required = false)
    var historico: HistoricoContratoService? = null

    private val logger = LoggerFactory.getLogger(EstornoNotaCanceladaVendaFuturaService::class.java)

    fun pendentes(filiais: List<Int>): List<ReclassificacaoNotaCancelada> =
        odbc.consultar(SqlResource.carregar("odbc/reclassificacao-nota-cancelada.sql"), mapOf("filiais" to filiais), 500).rows.map {
            ReclassificacaoNotaCancelada(inteiro(it["DocEntry"]), inteiro(it["DocNum"]), inteiro(it["Contrato"]),
                inteiro(it["TransId"]), it["Valor"]?.toString()?.toBigDecimal() ?: java.math.BigDecimal.ZERO)
        }

    /** Uma nota por vez: falha numa (periodo fechado, outra instancia ja estornou) nao impede as outras. */
    fun estornarPendentes(filiais: List<Int>): List<ReclassificacaoNotaCancelada> = pendentes(filiais).filter {
        try {
            journals.cancel(it.transId.toString())
            logger.info("VFET {} estornado: NF {} do contrato [{}] foi cancelada", it.transId, it.docNum, it.contrato)
            historico?.registrar(it.contrato, TipoEventoContrato.RECLASSIFICACAO_ESTORNADA, DocumentoEvento("OJDT", it.transId),
                valor = it.valor, detalhe = "NF ${it.docNum} cancelada")
            true
        } catch (e: Exception) {
            logger.error("Nao foi possivel estornar o VFET ${it.transId} da NF cancelada ${it.docNum} do contrato [${it.contrato}]", e)
            false
        }
    }

    private fun inteiro(v: Any?) = v.toString().toBigDecimal().intValueExact()
}
