package br.andrew.sap.services.pricing

import br.andrew.sap.model.comercial.PrazoPagamentoDto
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sistema.Comissao
import br.andrew.sap.services.comercial.PrazoPagamentoService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

enum class ModoLimiteDesconto { LOG, BLOQUEIO;
    companion object {
        fun from(valor: String?): ModoLimiteDesconto =
            if (valor?.trim()?.lowercase() == "bloqueio") BLOQUEIO else LOG
    }
}

/** Desconto do vendedor numa linha, comparado com o teto da comissao da tabela de preco. */
data class AvaliacaoDesconto(
    val itemCode: String,
    val idTabela: Int,
    val comissao: String?,
    val teto: BigDecimal,
    val desconto: BigDecimal,
) {
    val acimaDoLimite: Boolean get() = desconto > teto.add(LimiteDescontoService.TOLERANCIA)
}

/**
 * Teto do desconto do vendedor: @COMISSAO.U_desconto da comissao ligada a tabela de preco da linha
 * (OPLN.U_tipoComissao). O limite vale para o desconto DO VENDEDOR, nao para o desconto/juros
 * financeiro da condicao de pagamento.
 *
 * Comissao sem U_desconto = teto 0 (falha fechada): e o que o front ja fazia quando o campo vinha vazio.
 *
 * `desconto.limite.modo` (log | bloqueio, padrao log) liga a trava da VENDA aos poucos: em log so
 * registra o que seria barrado. A troca de venda futura nao depende do modo: acima do teto ela
 * sempre exige a liberacao DESCONTO_CONTRATO.
 */
@Service
class LimiteDescontoService(
    private val comissaoService: ComissaoService,
    private val prazoPagamentoService: PrazoPagamentoService,
    @Value("\${desconto.limite.modo:log}") modo: String = "log",
) {
    private val log = LoggerFactory.getLogger(LimiteDescontoService::class.java)
    val modo: ModoLimiteDesconto = ModoLimiteDesconto.from(modo)

    fun teto(comissao: Comissao): BigDecimal =
        BigDecimal((comissao.U_desconto ?: 0.0).toString()).setScale(2, RoundingMode.HALF_UP)

    /**
     * Desconto efetivo da linha: 1 - precoNegociado / precoComCondicao, em %. Pega desconto
     * "escondido" no preco quando o DiscountPercent vem zerado.
     */
    fun descontoEfetivo(precoBase: Double, descontoCondicao: Double, jurosCondicao: Double, precoNegociado: Double): BigDecimal {
        val cem = BigDecimal(100)
        val comCondicao = BigDecimal(precoBase.toString())
            .multiply(BigDecimal.ONE.subtract(BigDecimal(descontoCondicao.toString()).divide(cem)))
            .multiply(BigDecimal.ONE.add(BigDecimal(jurosCondicao.toString()).divide(cem)))
        if (comCondicao.signum() <= 0) return BigDecimal.ZERO.setScale(2)
        return BigDecimal.ONE.subtract(BigDecimal(precoNegociado.toString()).divide(comCondicao, 10, RoundingMode.HALF_UP))
            .multiply(cem).setScale(2, RoundingMode.HALF_UP)
    }

    fun avaliar(itemCode: String, idTabela: Int, desconto: Double): AvaliacaoDesconto {
        val comissao = comissaoService.getByIdTabela(idTabela)
        return AvaliacaoDesconto(itemCode, idTabela, comissao.Code, teto(comissao),
            BigDecimal(desconto.toString()).setScale(2, RoundingMode.HALF_UP))
    }

    /**
     * Desconto de cada linha de um pedido/cotacao contra o teto (regra 2.1 do plano):
     * descontoVendedor = max(DiscountPercent, desconto efetivo no preco). O efetivo pega desconto
     * "escondido" no U_preco_negociado com DiscountPercent zerado.
     *
     * Fora da conta: retirada de venda futura (documento com U_venda_futura, preco do contrato) e
     * linha sem tabela, sem preco base ou sem preco negociado. Condicao do documento que nao existe
     * na tabela: o efetivo nao e calculado (so o DiscountPercent conta), para nao acusar o desconto
     * financeiro da condicao como desconto do vendedor.
     *
     * Bonificacao (OUSG.FreeChrgBP) e filial-cliente ficam para a TN, que tem as tabelas a mao.
     */
    fun avaliarDocumento(documento: Document): List<AvaliacaoDesconto> {
        if (documento.U_venda_futura != null) return emptyList()
        val comissoes = mutableMapOf<Int, Comissao>()
        val prazos = mutableMapOf<Int, List<PrazoPagamentoDto>>()
        val condicao = documento.paymentGroupCode?.toString()
        return documento.DocumentLines.mapNotNull { linha ->
            val tabela = linha.U_idTabela ?: linha.PriceList ?: return@mapNotNull null
            val itemCode = linha.ItemCode ?: return@mapNotNull null
            val negociado = linha.U_preco_negociado?.takeIf { it > 0.0 } ?: return@mapNotNull null
            val base = linha.U_preco_base?.takeIf { it > 0.0 } ?: return@mapNotNull null
            val comissao = comissoes.getOrPut(tabela) { comissaoService.getByIdTabela(tabela) }
            val prazo = condicao?.let { c ->
                prazos.getOrPut(tabela) { prazoPagamentoService.getByTabelaParaContrato(tabela) }.firstOrNull { it.GroupNum == c }
            }
            val efetivo = prazo?.let { descontoEfetivo(base, it.U_desconto, it.U_juros, negociado) } ?: BigDecimal.ZERO
            val informado = BigDecimal((linha.DiscountPercent ?: 0.0).toString()).setScale(2, RoundingMode.HALF_UP)
            AvaliacaoDesconto(itemCode, tabela, comissao.Code, teto(comissao), informado.max(efetivo))
        }
    }

    /** Linhas acima do teto; registra em log o que encontrou (modo log e diagnostico). */
    fun acimaDoLimite(documento: Document): List<AvaliacaoDesconto> =
        avaliarDocumento(documento).filter { it.acimaDoLimite }.also { acima ->
            if (acima.isNotEmpty())
                log.warn("Desconto acima do limite da comissao (modo {}): cliente {} filial {} - {}", modo,
                    documento.CardCode, documento.getBPL_IDAssignedToInvoice(),
                    acima.joinToString("; ") { "${it.itemCode} ${it.desconto}% (teto ${it.teto}%)" })
        }

    companion object {
        /** Folga de 0,01 ponto percentual, a mesma ordem de grandeza da TOLERANCIA_PRECO. */
        val TOLERANCIA = BigDecimal("0.01")
    }
}
