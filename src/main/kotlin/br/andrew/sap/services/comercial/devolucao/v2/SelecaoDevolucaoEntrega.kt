package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.producao.BatchStock
import br.andrew.sap.model.sap.documents.base.Product
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/** Pure selection validation against a fresh, already authorized availability snapshot. */
@Component
class SelecaoDevolucaoEntrega {
    fun validar(itens: ItensDevolucao, pedido: PedidoDevolucaoEntrega, casasQuantidade: Int): SelecaoValidada {
        require(casasQuantidade >= 0) { "Precisão de quantidade inválida" }
        require(pedido.chave.matches(Regex("[A-Za-z0-9-]{8,64}"))) { "Chave da operação inválida" }
        require(pedido.linhas.isNotEmpty()) { "Selecione ao menos uma linha" }
        require(pedido.linhas.map { it.linha }.distinct().size == pedido.linhas.size) { "Linha duplicada" }
        require(itens.linhas.map { it.linha }.distinct().size == itens.linhas.size) { "Disponibilidade de linha ambígua" }
        val disponibilidade = itens.linhas.associateBy { it.linha }
        val ordenadas = pedido.linhas.sortedBy { it.linha }
        var mercadoria = BigDecimal.ZERO
        var frete = BigDecimal.ZERO
        var tributos = BigDecimal.ZERO
        val valores = itens.valores
        val valoresPorLinha = valores?.linhas?.associateBy { it.linha }.orEmpty()
        val semFrete = mutableListOf<Int>()
        var estimavel = valores != null
        val linhasOrin = ordenadas.mapIndexed { indice, selecao ->
            val original = requireNotNull(disponibilidade[selecao.linha]) { "Linha não encontrada na nota" }
            require(selecao.item == original.item) { "Item não corresponde à linha da nota" }
            validarQuantidade(selecao.quantidade, casasQuantidade)
            require(selecao.quantidade <= original.disponivel) { "Quantidade maior que a disponível" }
            require(selecao.lotes.map { it.lote }.distinct().size == selecao.lotes.size) { "Lote duplicado" }
            require(original.lotes.map { it.lote }.distinct().size == original.lotes.size) { "Disponibilidade de lote ambígua" }
            val lotesDisponiveis = original.lotes.associateBy { it.lote }
            if (original.gerenciadoPorLote) {
                require(selecao.lotes.isNotEmpty()) { "Selecione os lotes" }
                require(selecao.lotes.fold(BigDecimal.ZERO) { soma, lote -> soma + lote.quantidade }.compareTo(selecao.quantidade) == 0) {
                    "A soma dos lotes deve corresponder à quantidade da linha"
                }
            } else require(selecao.lotes.isEmpty()) { "Item não gerenciado por lote" }
            val lotes = selecao.lotes.sortedBy { it.lote }.map { lote ->
                validarQuantidade(lote.quantidade, casasQuantidade)
                val disponivel = requireNotNull(lotesDisponiveis[lote.lote]) { "Lote não encontrado na linha" }
                require(lote.quantidade <= disponivel.disponivel) { "Quantidade do lote maior que a disponível" }
                BatchStock(lote.lote, lote.quantidade.toPlainString(), null, indice, selecao.item)
            }
            val base = valoresPorLinha[selecao.linha]
            if (valores == null || base == null) estimavel = false
            else {
                fun proporcional(valor: BigDecimal) =
                    valor.multiply(selecao.quantidade).divide(original.entregue, valores.casas, RoundingMode.HALF_UP)
                mercadoria += proporcional(base.mercadoria)
                frete += proporcional(base.frete)
                tributos += proporcional(base.tributos)
                if (base.frete.signum() == 0 && valores.freteNota.signum() != 0) semFrete += selecao.linha
            }
            Product(selecao.item, selecao.quantidade.toPlainString(), "").apply {
                BaseType = 13
                BaseEntry = itens.nota
                BaseLine = selecao.linha
                BatchNumbers = lotes
            }
        }
        val assinatura = buildString {
            append(itens.contrato).append(':').append(itens.nota).append(':')
            campo(itens.versao)
            ordenadas.forEach { linha ->
                append(';').append(linha.linha).append('='); campo(linha.item); campo(numero(linha.quantidade))
                linha.lotes.sortedBy { it.lote }.forEach { lote -> campo(lote.lote); campo(numero(lote.quantidade)) }
            }
        }
        // Money is an estimate only (INTERFACE §3): Front A moves money from the ORIN DocTotal read back after posting.
        if (!estimavel || valores == null) {
            val zero = BigDecimal.ZERO.setScale(2)
            return SelecaoValidada(linhasOrin, zero, zero, zero, assinatura, itens.bloqueios +
                Bloqueio("ESTIMATIVA_INCOMPLETA", "Não foi possível calcular o valor estimado da devolução: faltam dados da nota no SAP."))
        }
        val avisos = mutableListOf<String>()
        if (tributos.signum() != 0) avisos += "Tributos e desonerações fora do valor das linhas (${moeda(tributos)} nesta devolução) " +
            "foram rateados proporcionalmente; o valor final é o da nota de crédito gerada no SAP."
        if (semFrete.isNotEmpty()) avisos += "A linha ${semFrete.joinToString(", ")} não carrega frete na nota; o frete estimado dela é zero."
        if (valores.freteSemLinha.signum() != 0) avisos += "A nota tem ${moeda(valores.freteSemLinha)} de despesas fora das linhas, " +
            "que não entram na estimativa."
        return SelecaoValidada(linhasOrin, mercadoria, frete, mercadoria + frete + tributos, assinatura, itens.bloqueios, avisos)
    }

    private fun moeda(valor: BigDecimal) = "R$ " + valor.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',')

    private fun validarQuantidade(valor: BigDecimal, casas: Int) {
        require(valor.signum() > 0 && valor.scale() <= casas) { "Quantidade inválida ou com precisão excedida" }
    }

    private fun numero(valor: BigDecimal) = valor.stripTrailingZeros().toPlainString()
    private fun StringBuilder.campo(valor: String) { append(valor.length).append(':').append(valor) }
}
