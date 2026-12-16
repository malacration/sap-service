package br.andrew.sap.services.comercial.troca

import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.services.pricing.AvaliacaoDesconto
import br.andrew.sap.services.pricing.LimiteDescontoService
import br.andrew.sap.services.security.liberacao.Liberacao
import org.springframework.stereotype.Service

class DescontosTroca(val avaliacoes: List<AvaliacaoDesconto>) {
    val acimaDoLimite: List<AvaliacaoDesconto> get() = avaliacoes.filter { it.acimaDoLimite }

    /**
     * Erro de um item acima do teto quando ha liberacao: o liberador pode ter informado um teto
     * proprio (Liberacao.limite). Sem liberacao nao e erro aqui: entra como liberacao faltante.
     */
    fun erroComLiberacao(a: AvaliacaoDesconto, liberacao: Liberacao?): String? {
        if (liberacao == null) return null
        // codigo antigo sem teto nao vale como "ilimitado"
        val limite = liberacao.limite
            ?: return "A liberacao de desconto nao tem teto: peca ao liberador um novo codigo com o teto (%)."
        return if (a.desconto > java.math.BigDecimal(limite.toString()).add(LimiteDescontoService.TOLERANCIA))
            "O desconto de ${a.desconto}% no produto ${a.itemCode} passa do teto liberado (${limite}%)."
        else null
    }

    fun avisos(): List<String> = acimaDoLimite.map {
        "Desconto de ${it.desconto}% no produto ${it.itemCode} acima do limite da comissao (${it.teto}%): precisa de liberacao de desconto."
    }

    fun detalhe(): String = acimaDoLimite.joinToString("; ") { "${it.itemCode} ${it.desconto}% (teto ${it.teto}%)" }
}

/**
 * Desconto dos produtos que ENTRAM na troca contra o teto da comissao da tabela. Itens que saem e
 * linhas antigas do contrato nao sao reavaliados. O preco ja foi conferido contra o DiscountPercent
 * em CondicaoPagamentoContratoService.validaPrecosDaTroca, entao basta o DiscountPercent.
 */
@Service
class DescontoTrocaService(private val limiteDesconto: LimiteDescontoService) {
    fun verificar(contrato: Contrato, pedido: PedidoTroca): DescontosTroca =
        DescontosTroca(pedido.itemRecebido.mapNotNull { item ->
            val tabela = item.PriceList ?: return@mapNotNull null
            val itemCode = item.ItemCode ?: return@mapNotNull null
            limiteDesconto.avaliar(itemCode, tabela, item.DiscountPercent ?: 0.0)
        })
}
