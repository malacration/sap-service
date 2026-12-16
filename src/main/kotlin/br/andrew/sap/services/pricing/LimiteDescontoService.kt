package br.andrew.sap.services.pricing

import br.andrew.sap.model.sistema.Comissao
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
    @Value("\${desconto.limite.modo:log}") modo: String = "log",
) {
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

    companion object {
        /** Folga de 0,01 ponto percentual, a mesma ordem de grandeza da TOLERANCIA_PRECO. */
        val TOLERANCIA = BigDecimal("0.01")
    }
}
