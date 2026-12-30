package br.andrew.sap.services.documents

import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Cotacao ou pedido digitado com desconto no cabecalho e recusado nas filiais que calculam o ICMS desonerado: o calculo nao roda com ele
 * ([CalculoDesoneradoPedido]) e o documento ficaria pendente para sempre (decisao do usuario de 2026-12-29). So para documento novo: o
 * desconto que o proprio calculo grava no cabecalho e os documentos ja salvos nao passam por aqui.
 */
@Component
class DescontoNoCabecalho(private val impostos: ImpostosDesonerados) {

    /** Antes de qualquer gravacao no SAP, inclusive a da autorizacao. */
    fun recusar(documento: Document) = recusar(documento,
        "Retire o desconto do cabeçalho e dê o desconto em cada produto. Nada foi gravado.")

    /** Venda retida antes desta regra: quem aprova nao consegue corrigir o documento. */
    fun recusarNaAprovacao(documento: Document) = recusar(documento,
        "Rejeite esta autorização e peça para refazer a venda com o desconto em cada produto. Nada foi criado.")

    private fun recusar(documento: Document, oQueFazer: String) {
        if (documento.getBPL_IDAssignedToInvoice().toIntOrNull() !in impostos.filiais || !temDesconto(documento)) return
        throw SituacaoRecusadaException(
            "O documento tem desconto no cabeçalho, e nesta filial isso impede o cálculo do ICMS desonerado. $oQueFazer")
    }

    /** O SAP tambem transforma em desconto de cabecalho um DocTotal menor que a soma do documento. */
    private fun temDesconto(documento: Document): Boolean =
        (documento.discountPercent ?: 0.0) != 0.0 ||
            documento.totalDiscount.temValor { it.signum() != 0 } ||
            documento.DocTotal.temValor { BigDecimal(documento.total().toString()) - it > CENTAVO }

    /** Valor que nao se le como numero ("3,50") conta como desconto: nao da para provar que nao e. */
    private fun String?.temValor(desconta: (BigDecimal) -> Boolean): Boolean =
        !isNullOrBlank() && trim().toBigDecimalOrNull().let { it == null || desconta(it) }

    private companion object {
        val CENTAVO = BigDecimal("0.01")
    }
}
