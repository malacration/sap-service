package br.andrew.sap.services.comercial.troca

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import tools.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal

/** Pending withdrawals reserve quantities until the quote or approval is resolved. */
@Service
class ReservasRetiradaVendaFutura(
    private val cotacoes: QuotationsService,
    private val odbc: OdbcClient,
) {
    private val logger = LoggerFactory.getLogger(ReservasRetiradaVendaFutura::class.java)

    fun existem(contrato: Int): Boolean {
        val abertas = cotacoes.getAll(Document::class.java, Filter(
            Predicate("U_venda_futura", contrato, Condicao.EQUAL),
            Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL),
            Predicate("DocumentStatus", DocumentStatus.bost_Open, Condicao.EQUAL)))
        if (abertas.isNotEmpty()) return true
        return pendentes(contrato).isNotEmpty()
    }

    /** Quantidade por item das retiradas que aguardam autorizacao (ainda sem cotacao no SAP). */
    fun emAutorizacao(contrato: Int): Map<String, BigDecimal> = pendentes(contrato).flatMap { payload ->
        val linhas = payload.get("DocumentLines")
        check(linhas != null && linhas.isArray) { "Autorização de retirada pendente sem itens" }
        linhas.toList().map { it.get("ItemCode").asText() to BigDecimal(it.get("Quantity").asText()) }
    }.groupBy({ it.first }, { it.second }).mapValues { (_, q) -> q.fold(BigDecimal.ZERO, BigDecimal::add) }

    /** Pelo banco: pelo Service Layer a leitura passava de 1 s em homologacao, mesmo com a tabela vazia. */
    private fun pendentes(contrato: Int): List<JsonNode> =
        odbc.consultar(SqlResource.carregar("odbc/autorizacoes-pendentes.sql"), emptyMap(), 5000).rows.mapNotNull { linha ->
            val payload = linha["Payload"]?.toString().orEmpty()
            val objeto = try { OData().mapper.readTree(payload)?.takeIf { it.isObject } } catch (e: Exception) { null }
            if (objeto == null) return@mapNotNull ilegivel(linha["Code"], payload, contrato)
            val valor = objeto.get("U_venda_futura")
            if (valor == null || valor.isNull) null
            else objeto.takeIf { (valor.asText().toIntOrNull() ?: throw IllegalStateException("Contrato inválido em autorização pendente")) == contrato }
        }

    /**
     * Payload que nao abre como JSON: so sai da conta se o texto dele diz que e de outro contrato. Deste contrato, ou sem dizer de
     * qual, falha: nao da para saber quanto ele reserva.
     */
    private fun ilegivel(autorizacao: Any?, payload: String, contrato: Int): JsonNode? {
        val contratos = CONTRATO_NO_TEXTO.findAll(payload).map { it.groupValues[1] }.toSet()
        if (contratos.isEmpty() || contrato.toString() in contratos)
            throw IllegalStateException("A autorização pendente $autorizacao está com o documento ilegível e pode ser " +
                "uma retirada do contrato $contrato; rejeite a autorização antes de continuar")
        logger.warn("Autorizacao pendente {} ilegivel, do contrato {}: ignorada para o contrato {}", autorizacao, contratos, contrato)
        return null
    }

    companion object {
        /** Exige o que vem depois do numero: em texto cortado, "65" poderia ser o comeco de 658. */
        private val CONTRATO_NO_TEXTO = Regex(""""U_venda_futura"\s*:\s*"?(\d+)"?\s*[,}]""")
    }
}
