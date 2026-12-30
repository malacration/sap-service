package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.services.comercial.emReais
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
        val valoradas = mutableListOf<LinhaValorada>()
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
                valoradas += LinhaValorada(selecao.linha, selecao.quantidade,
                    base.preco?.multiply(selecao.quantidade)?.setScale(valores.casas, RoundingMode.HALF_UP) ?: proporcional(base.mercadoria),
                    proporcional(base.frete), proporcional(base.tributos), base)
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
        if (semFrete.isNotEmpty()) avisos += "A linha ${semFrete.joinToString(", ")} não carrega frete na nota; $FRETE_ZERO"
        // Frete no cabecalho da nota (como a entrega da venda futura grava): a ORIN do portal nao leva despesas e
        // a TN 88 exige o frete proporcional; sem prova em HMG de que o Service Layer copia, bloqueia.
        val bloqueios = itens.bloqueios + if (valores.freteSemLinha.signum() == 0) emptyList() else listOf(Bloqueio(
            "FRETE_CABECALHO_NAO_VALIDADO", "A nota tem ${valores.freteSemLinha.emReais()} de frete fora das linhas, que a devolução " +
                "pelo portal ainda não leva. Faça a devolução no SAP."))
        return SelecaoValidada(linhasOrin, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, assinatura, bloqueios, avisos)
            .somar(valoradas)
    }

    /** Totals of the selection from its lines, with the SAP rounding: each deduction is rounded on its own line. */
    private fun SelecaoValidada.somar(linhas: List<LinhaValorada>): SelecaoValidada {
        fun soma(valor: (LinhaValorada) -> BigDecimal) = linhas.fold(BigDecimal.ZERO) { total, l -> total + valor(l) }
        val tributos = soma { l ->
            fun deduzir(valor: BigDecimal, fator: BigDecimal?) =
                (fator ?: BigDecimal.ZERO).multiply(valor).setScale(l.base.mercadoria.scale(), RoundingMode.HALF_UP)
            l.tributos - deduzir(l.mercadoria, l.base.deducao) - deduzir(l.frete, l.base.deducaoFrete)
        }
        val mercadoria = soma { it.mercadoria }
        val frete = soma { it.frete }
        val aviso = when {
            tributos.signum() == 0 -> emptyList()
            linhas.all { it.base.deducao != null } -> listOf("$DESCONTADO (${tributos.negate().emReais()}).")
            else -> listOf("$RATEADO (${tributos.emReais()} nesta devolução) foram rateados proporcionalmente; o valor final é o da " +
                "nota de crédito gerada no SAP.")
        }
        return copy(valorMercadoria = mercadoria, valorFrete = frete, valorDevolucaoEstimado = mercadoria + frete + tributos,
            linhas = linhas, avisos = aviso + avisos.filterNot { it.startsWith(DESCONTADO) || it.startsWith(RATEADO) })
    }

    /**
     * Replaces the estimated freight with the one the ORIN will send, so the preview equals the posted freight to the cent
     * (cumulative rounding across partial returns lives only in the resolver). Not ready or not estimable: unchanged.
     */
    fun comFreteEnviado(selecao: SelecaoValidada, fiscal: ParametrosFiscais): SelecaoValidada {
        if (fiscal.status != "PRONTO" || selecao.bloqueios.any { it.codigo == "ESTIMATIVA_INCOMPLETA" }) return selecao
        val daLinha = fiscal.linhas.associate { it.linha to it.despesas.fold(BigDecimal.ZERO) { soma, d -> soma + d.valor } }
        // SAP spreads the header freight over the lines by their amount (RIN13); the last one takes the rest
        val cabecalho = (fiscal.frete?.valor ?: BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)
        val mercadoria = selecao.valorMercadoria
        var restante = cabecalho
        val linhas = selecao.linhas.mapIndexed { indice, l ->
            val parte = if (indice == selecao.linhas.lastIndex || mercadoria.signum() == 0) restante
                else cabecalho.multiply(l.mercadoria).divide(mercadoria, 2, RoundingMode.HALF_UP).min(restante)
            restante -= parte
            l.copy(frete = parte + (daLinha[l.linha] ?: BigDecimal.ZERO))
        }
        return selecao.somar(linhas).let {
            if (it.valorFrete.signum() == 0) it else it.copy(avisos = it.avisos.filterNot { a -> a.endsWith(FRETE_ZERO) })
        }
    }

    /**
     * Closes the invoice to the cent, with the same value in the preview and in the ORIN. Every part is rounded on its own, so
     * the parts may add up to R$ 0.01 more (or less) than the invoice. On the return that takes the whole invoice SAP fixes the
     * total by itself with a header discount of -0.01/+0.01 (seen in HMG on 2026-12-22), which the preview did not know of.
     * [saldo] = invoice total less the returns already posted.
     *
     * Here the difference goes into the LineTotal of the largest line instead, so nothing is left for SAP to correct. A return
     * worth more than what is left for any other reason is refused before anything is posted.
     */
    fun fecharNota(selecao: SelecaoValidada, itens: ItensDevolucao, saldo: BigDecimal): SelecaoValidada {
        if (selecao.linhas.isEmpty() || selecao.bloqueios.any { it.codigo == "ESTIMATIVA_INCOMPLETA" }) return selecao
        val diferenca = selecao.valorDevolucaoEstimado - saldo
        if (diferenca.signum() == 0) return selecao
        val quantidades = selecao.linhas.associate { it.linha to it.quantidade }
        val ultima = itens.linhas.all { it.disponivel.compareTo(quantidades[it.linha] ?: BigDecimal.ZERO) == 0 }
        if (ultima && CentavosDevolucao.residuo(diferenca.abs())) {
            val maior = selecao.linhas.maxBy { it.mercadoria }
            val passo = BigDecimal("0.01").let { if (diferenca.signum() > 0) it.negate() else it }
            // a cent on the line may be absorbed by the rounding of its deduction, hence the search
            (1..20).asSequence().map { maior.mercadoria + passo.multiply(BigDecimal(it)) }.filter { it.signum() > 0 }
                .map { valor -> valor to selecao.somar(selecao.linhas.map { l -> if (l === maior) l.copy(mercadoria = valor) else l }) }
                .firstOrNull { (_, ajustada) -> ajustada.valorDevolucaoEstimado.compareTo(saldo) == 0 }
                ?.let { (valor, ajustada) ->
                    selecao.linhasOrin.single { it.BaseLine == maior.linha }.LineTotal = valor.toDouble()
                    return ajustada
                }
        }
        if (diferenca.signum() < 0) return selecao
        return selecao.copy(bloqueios = selecao.bloqueios + Bloqueio("VALOR_ACIMA_DA_NOTA", "Esta devolução " +
            "(${selecao.valorDevolucaoEstimado.emReais()}) passa do que ainda resta da nota (${saldo.emReais()}). Confira no SAP as " +
            "devoluções anteriores."))
    }

    private companion object {
        const val FRETE_ZERO = "o frete estimado dela é zero."
        const val RATEADO = "Tributos e desonerações fora do valor das linhas"
        const val DESCONTADO = "O valor da devolução já desconta o ICMS desonerado"
    }

    private fun validarQuantidade(valor: BigDecimal, casas: Int) {
        require(valor.signum() > 0 && valor.scale() <= casas) { "Quantidade inválida ou com precisão excedida" }
    }

    private fun numero(valor: BigDecimal) = valor.stripTrailingZeros().toPlainString()
    private fun StringBuilder.campo(valor: String) { append(valor.length).append(':').append(valor) }
}
