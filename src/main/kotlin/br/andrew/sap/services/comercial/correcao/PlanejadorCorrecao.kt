package br.andrew.sap.services.comercial.correcao

import java.math.BigDecimal

/** Uma gravacao do changeset da correcao. */
sealed interface OperacaoCorrecao {
    val texto: String

    data class CancelarConciliacao(val numero: Int) : OperacaoCorrecao {
        override val texto get() = "Cancelar a conciliação $numero"
    }
    data class CancelarApropriacao(val docEntry: Int, val docNum: String?, val valor: BigDecimal) : OperacaoCorrecao {
        override val texto get() = "Cancelar com data de hoje a apropriação ${docNum ?: docEntry} (${valor.reais()} voltam para o adiantamento)"
    }
    data class Apropriar(val nota: DocumentoFoto, val reclassificacao: Int, val adiantamento: DocumentoFoto, val valor: BigDecimal) : OperacaoCorrecao {
        override val texto get() = "Apropriar com data de hoje ${valor.reais()} do adiantamento ${adiantamento.docNum} na NF ${nota.docNum}"
    }
    data class MarcarNotaDevolvida(val docEntry: Int, val docNum: String?) : OperacaoCorrecao {
        override val texto get() = "Marcar a NF ${docNum ?: docEntry} como devolvida, para a rotina não apropriar de novo"
    }
    data class LiberarDevolucao(val docEntry: Int, val docNum: String?) : OperacaoCorrecao {
        override val texto get() = "Tirar a devolução ${docNum ?: docEntry} da fila da rotina automática"
    }
    data class VincularDevolucao(val docEntry: Int, val docNum: String?, val contrato: Int) : OperacaoCorrecao {
        override val texto get() = "Vincular a devolução ${docNum ?: docEntry} ao contrato $contrato"
    }
    data class MudarCodigo(val transId: Int, val codigo: String) : OperacaoCorrecao {
        override val texto get() = "Mudar o código do lançamento $transId para $codigo"
    }
    data class Lancar(val codigo: String, val memo: String, val referencia: String, val linhas: List<LinhaCorrecao>) : OperacaoCorrecao {
        /** Sobra do cliente continua credito dele (decisao do usuario de 2026-12-22): fora do cliente, so debito na conta de perda. */
        init {
            require(linhas.all { it.parceiro || (it.conta == PlanejadorCorrecao.CONTA_PERDA && it.credito.signum() == 0) }) {
                "Correção não pode lançar ganho nem usar outra conta de resultado"
            }
        }
        override val texto get() = "Lançar $codigo com data de hoje: " + linhas.joinToString(" / ") {
            (if (it.debito.signum() > 0) "débito ${it.debito.reais()}" else "crédito ${it.credito.reais()}") +
                " em ${it.conta}" + (if (it.parceiro) " (cliente)" else "")
        }
    }
    /** [porConta]: linhas de conta contabil, nao do cliente. */
    data class Conciliar(val porConta: Boolean, val debitos: List<PartidaFoto>, val creditos: List<PartidaFoto>) : OperacaoCorrecao {
        init {
            val d = debitos.map { it.abertoDebito }.total(); val c = creditos.map { it.abertoCredito }.total()
            require(d.signum() > 0 && d.compareTo(c) == 0) { "A conciliação não fecha: débito ${d.reais()} e crédito ${c.reais()}" }
        }
        override val texto get() = "Conciliar ${debitos.map { it.abertoDebito }.total().reais()} " +
            (if (porConta) "na conta ${debitos.first().conta}" else "do cliente") + ": " +
            debitos.joinToString(" + ") { "${it.transId}/${it.linha}" } + " com " + creditos.joinToString(" + ") { "${it.transId}/${it.linha}" }
    }
}

data class LinhaCorrecao(val conta: String, val parceiro: Boolean, val debito: BigDecimal, val credito: BigDecimal)

/** O que falta depois do changeset, porque depende do numero dos lancamentos novos. Tudo idempotente pelos saldos em aberto. */
enum class Conclusao { NENHUMA, FECHAR_DEVOLUCAO, CONCILIAR_ESTORNO, BAIXAR_COM_SPREAD, DEVOLVER_ADIANTAMENTO, APROPRIAR, REVISAR_STATUS, CONCILIAR_APROPRIACAO }

/** [exigeTn7Liquida]: apropria o que ficou de uma nota com devolucao, o que a TN 7 antiga (sap-sql) recusa depois do lote ja gravado. */
data class PlanoCorrecao(val operacoes: List<OperacaoCorrecao>, val conclusao: Conclusao, val passosConclusao: List<String>,
                         val exigeTn7Liquida: Boolean = false) {
    val passos get() = operacoes.map { it.texto } + passosConclusao

    /**
     * Sem a troca de codigo dos lancamentos de mes bloqueado, que o SAP recusa: a contabilidade e a mesma e quem le usa o codigo
     * que vale. A reclassificacao repetida (AROU) e outra coisa: com o codigo antigo a nota ficaria com duas.
     */
    fun semCodigoDe(bloqueados: Set<Int>): PlanoCorrecao {
        val presas = operacoes.filterIsInstance<OperacaoCorrecao.MudarCodigo>().filter { it.transId in bloqueados }
        require(presas.none { it.codigo == "AROU" }) {
            "O lançamento ${presas.first { it.codigo == "AROU" }.transId} é de um mês bloqueado e o SAP não deixa mudar o código dele"
        }
        return copy(operacoes = operacoes - presas.toSet())
    }
}

/**
 * Monta a receita de cada correcao a partir da foto ESPERADA (fixa na lista). Funcao pura: a mesma foto da sempre os mesmos
 * lancamentos, e por isso a previa mostra exatamente o que sera gravado. Qualquer coisa fora do formato da classe lanca
 * IllegalArgumentException: a lista esta errada e a linha nao aplica.
 *
 * Devolucao (com ou sem apropriacao): leva a nota ao mesmo estado final da devolucao pelo portal
 * (DevolucaoEntregaVendaFuturaService): VFDV por devolucao, cliente e redutora conciliados, saldo devolvido livre no
 * adiantamento e, na devolucao parcial, o que ficou com o cliente reapropriado. O VFDV e o lancamento oposto da reclassificacao.
 */
object PlanejadorCorrecao {
    fun planejar(item: CorrecaoPendencia): PlanoCorrecao {
        require(item.valor.signum() > 0 || item.classe == ClasseCorrecao.STATUS_CONTRATO) { "Correção ${item.id} sem valor" }
        require(!item.classe.centavos || item.valor <= LIMITE_CENTAVOS) {
            "Correção ${item.id}: ${item.valor.reais()} passa do limite de ${LIMITE_CENTAVOS.reais()} do ajuste de centavos"
        }
        return when (item.classe) {
            ClasseCorrecao.DEVOLUCAO_APROPRIADA, ClasseCorrecao.DEVOLUCAO_SEM_APROPRIACAO -> devolucao(item)
            ClasseCorrecao.RECREDITO_SEM_CONCILIACAO -> recredito(item)
            ClasseCorrecao.APROPRIACAO_DUPLICADA -> duplicada(item)
            ClasseCorrecao.AJUSTE_SPREAD -> spread(item)
            ClasseCorrecao.ADIANTAMENTO_PAGO_A_MENOR -> pagoAMenor(item)
            ClasseCorrecao.ADIANTAMENTO_CENTAVOS_NAO_PAGO -> naoPago(item)
            ClasseCorrecao.ENTREGA_SEM_APROPRIACAO -> semApropriacao(item)
            ClasseCorrecao.DEVOLUCAO_AVULSA -> avulsa(item)
            ClasseCorrecao.DEVOLUCAO_SEM_RECLASSIFICACAO -> semReclassificacao(item)
            ClasseCorrecao.ENTREGA_CANCELADA_APROPRIADA -> entregaCancelada(item)
            ClasseCorrecao.ENTREGA_CANCELADA_RECLASSIFICADA -> reclassificacaoDeEntregaCancelada(item)
            ClasseCorrecao.APROPRIACAO_NOTA_ERRADA -> notaErrada(item)
            ClasseCorrecao.STATUS_CONTRATO -> status(item)
        }
    }

    private class Reclassificacao(val doc: DocumentoFoto, val cliente: PartidaFoto, val redutora: PartidaFoto)

    private fun Foto.um(vararg tipos: String): DocumentoFoto = documentos(*tipos).let {
        require(it.size == 1) { "Esperado um documento ${tipos.joinToString("/")} e a lista tem ${it.size}" }
        it.single()
    }

    /** Credito do cliente e debito da redutora (as duas pernas sao do cliente), ambos pelo total da nota. */
    private fun Foto.reclassificacao(doc: DocumentoFoto, total: BigDecimal): Reclassificacao {
        val pernas = partidas(doc.transId)
        val credito = pernas.singleOrNull { it.parceiro && it.credito.igual(total) && it.debito.signum() == 0 }
        val debito = pernas.singleOrNull { it.parceiro && it.debito.igual(total) && it.credito.signum() == 0 }
        require(pernas.size == 2 && credito != null && debito != null && credito.conta != debito.conta) {
            "A reclassificação ${doc.transId} não tem as duas pernas do cliente no total da nota"
        }
        return Reclassificacao(doc, credito, debito)
    }

    /** Conciliacao manual que tem so a redutora da reclassificacao e a apropriacao. */
    private fun Foto.conciliacaoDaApropriacao(reclassificacao: Reclassificacao, apropriacao: DocumentoFoto): ConciliacaoFoto {
        val numero = requireNotNull(reclassificacao.redutora.conciliacoes.singleOrNull()) {
            "A redutora da reclassificação ${reclassificacao.doc.transId} não está em uma conciliação única"
        }
        val conciliacao = conciliacoes.single { it.numero == numero }
        val membros = (partidas(apropriacao.transId).filter { it.parceiro } + reclassificacao.redutora).map { "${it.transId}/${it.linha}" }.toSet()
        require(conciliacao.tipo == 0 && conciliacao.partidas.toSet() == membros) {
            "A conciliação $numero não é só da reclassificação com a apropriação ${apropriacao.docNum}"
        }
        return conciliacao
    }

    private fun Foto.apropriacaoCompleta(apropriacao: DocumentoFoto, total: BigDecimal) {
        val sacado = documentos("SAQUE").filter { it.transId == apropriacao.docEntry }.map { it.valor }.total()
        require(apropriacao.valor.igual(total) && sacado.igual(total)) {
            "A apropriação ${apropriacao.docNum} não sacou exatamente o total da nota"
        }
    }

    /**
     * So quando ainda nao esta marcada: um PATCH a toa em nota antiga pode ser recusado pelo SAP (periodo de apuracao fiscal
     * encerrado) e desfaria o lote inteiro.
     */
    private fun marcar(nota: DocumentoFoto) = OperacaoCorrecao.MarcarNotaDevolvida(nota.docEntry, nota.docNum).takeIf { nota.marca != "1" }

    private fun estornoReclassificacao(contrato: Int, orin: DocumentoFoto, r: Reclassificacao) =
        OperacaoCorrecao.Lancar("VFDV", memoVfdv(contrato, orin.docNum), orin.docNum!!, listOf(
            LinhaCorrecao(r.redutora.conta, true, BigDecimal.ZERO, orin.valor.dinheiro()),
            LinhaCorrecao(r.cliente.conta, true, orin.valor.dinheiro(), BigDecimal.ZERO)))

    private fun devolucao(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA")
        val devolucoes = foto.documentos("ORIN").sortedBy { it.docEntry }
        val devolvido = devolucoes.map { it.valor }.total()
        require(devolvido.signum() > 0 && devolvido <= nota.valor && devolvido.igual(item.valor)) { "Valor devolvido não confere com a lista" }
        require(foto.documentos("AROU", "RECREDITO").isEmpty()) {
            "A devolução já recreditou o adiantamento pelo processo antigo; cancelar a apropriação creditaria o cliente duas vezes"
        }
        val apropriada = item.classe == ClasseCorrecao.DEVOLUCAO_APROPRIADA
        val reclassificacao = foto.reclassificacao(foto.um("VFET", "VFEC"), nota.valor)
        val fica = (nota.valor - devolvido).dinheiro()
        val operacoes = mutableListOf<OperacaoCorrecao>()
        marcar(nota)?.let { operacoes += it }

        if (apropriada) {
            require(reclassificacao.doc.tipo == "VFEC") { "A reclassificação da nota apropriada devia ser VFEC" }
            val apropriacao = foto.um("APROPRIACAO")
            foto.apropriacaoCompleta(apropriacao, nota.valor)
            operacoes += OperacaoCorrecao.CancelarConciliacao(foto.conciliacaoDaApropriacao(reclassificacao, apropriacao).numero)
            operacoes += OperacaoCorrecao.CancelarApropriacao(apropriacao.docEntry, apropriacao.docNum, apropriacao.valor)
            operacoes += OperacaoCorrecao.MudarCodigo(reclassificacao.doc.transId, "VFET")
        } else {
            require(reclassificacao.doc.tipo == "VFET" && foto.documentos("APROPRIACAO").isEmpty()) { "A nota não devia ter apropriação" }
            require(fica.signum() == 0) { "Devolução parcial sem apropriação não está na receita" }
        }

        val estornos = foto.documentos("VFDV")
        require(estornos.map { it.docNum }.toSet().size == estornos.size && estornos.all { e -> devolucoes.any { it.docNum == e.docNum } }) {
            "VFDV repetido ou de outra devolução"
        }
        var redutoraCredito = BigDecimal.ZERO
        var clienteDebito = foto.partidas(nota.transId).filter { it.parceiro }.map { it.abertoDebito - it.abertoCredito }.total()
        devolucoes.forEach { orin ->
            val vfdv = estornos.singleOrNull { it.docNum == orin.docNum }
            if (vfdv == null) {
                operacoes += estornoReclassificacao(item.contrato, orin, reclassificacao)
                redutoraCredito += orin.valor
                clienteDebito += orin.valor
            } else {
                val pernas = foto.partidas(vfdv.transId)
                val redutora = pernas.singleOrNull { it.parceiro && it.conta == reclassificacao.redutora.conta && it.credito.igual(orin.valor) }
                val cliente = pernas.singleOrNull { it.parceiro && it.conta == reclassificacao.cliente.conta && it.debito.igual(orin.valor) }
                require(pernas.size == 2 && redutora != null && cliente != null) {
                    "O VFDV ${vfdv.transId} não estorna a redutora do cliente"
                }
                redutoraCredito += redutora.abertoCredito
                clienteDebito += cliente.abertoDebito
            }
        }

        val redutoraDebito = if (apropriada) nota.valor else reclassificacao.redutora.abertoDebito
        require((redutoraDebito - redutoraCredito).igual(fica)) { "A conta redutora não fecha com o saldo de ${fica.reais()} que fica na nota" }
        val clienteCredito = reclassificacao.cliente.abertoCredito
        require(clienteDebito.igual(clienteCredito)) {
            "O lado do cliente não fecha: débito ${clienteDebito.reais()} e crédito ${clienteCredito.reais()}"
        }

        val conclusao = buildList {
            if (clienteCredito.signum() > 0) add("Conciliar ${clienteCredito.reais()} do cliente: nota e VFDV com a reclassificação ${reclassificacao.doc.transId}")
            if (fica.signum() > 0) add("Reapropriar ${fica.reais()}, o que ficou com o cliente, com os adiantamentos do contrato")
            if (redutoraDebito.signum() > 0) add("Conciliar a conta redutora ${reclassificacao.redutora.conta}")
        }
        return PlanoCorrecao(operacoes, Conclusao.FECHAR_DEVOLUCAO, conclusao, exigeTn7Liquida = fica.signum() > 0)
    }

    /** So conciliacao: os lancamentos da devolucao antiga ja existem e os valores sao iguais. */
    private fun recredito(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA")
        require(foto.documentos("RECREDITO").isNotEmpty()) { "A devolução não tem o adiantamento do recrédito" }
        val vfdv = foto.partidas(foto.um("VFDV").transId)
        val arou = foto.partidas(foto.um("AROU").transId)
        val credito = vfdv.singleOrNull { !it.parceiro && it.abertoCredito.igual(item.valor) }
        val debito = arou.singleOrNull { !it.parceiro && it.abertoDebito.igual(item.valor) }
        require(credito != null && debito != null && credito.conta == debito.conta) {
            "O VFDV e o AROU não estão em aberto pelo mesmo valor na mesma conta"
        }
        val reclassificacao = foto.reclassificacao(foto.um("VFEC"), nota.valor)
        val cliente = vfdv.single { it.parceiro }
        require(cliente.abertoDebito.igual(reclassificacao.cliente.abertoCredito)) { "O lado do cliente não fecha" }
        return PlanoCorrecao(listOfNotNull(
            if (cliente.aberta) OperacaoCorrecao.Conciliar(false, listOf(cliente), listOf(reclassificacao.cliente)) else null,
            OperacaoCorrecao.Conciliar(true, listOf(debito), listOf(credito))), Conclusao.NENHUMA, emptyList())
    }

    private fun duplicada(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA")
        require(foto.documentos("ORIN", "AROU", "RECREDITO").isEmpty()) { "A nota apropriada em duplicidade tem devolução" }
        val apropriacoes = foto.documentos("APROPRIACAO")
        require(apropriacoes.size == 2 && apropriacoes.count { it.docEntry == item.manter } == 1) { "Apropriação que fica não identificada" }
        apropriacoes.forEach { foto.apropriacaoCompleta(it, nota.valor) }
        val sobra = apropriacoes.single { it.docEntry != item.manter }
        val linhasSobra = foto.partidas(sobra.transId).filter { it.parceiro }.map { "${it.transId}/${it.linha}" }.toSet()
        val reclassificacoes = foto.documentos("VFEC").map { foto.reclassificacao(it, nota.valor) }
        require(reclassificacoes.size == 2) { "A nota devia ter duas reclassificações VFEC" }
        val (repetidas, mantidas) = reclassificacoes.partition { r ->
            foto.conciliacoes.any { it.numero in r.redutora.conciliacoes && it.partidas.any { p -> p in linhasSobra } }
        }
        val repetida = requireNotNull(repetidas.singleOrNull()) { "Reclassificação da apropriação repetida não identificada" }
        require(mantidas.single().let { !it.cliente.aberta && !it.redutora.aberta }) { "A reclassificação que fica não está conciliada" }
        require(repetida.cliente.abertoCredito.igual(nota.valor) && item.valor.igual(nota.valor)) { "O crédito repetido do cliente não está todo em aberto" }
        return PlanoCorrecao(listOf(
            OperacaoCorrecao.CancelarConciliacao(foto.conciliacaoDaApropriacao(repetida, sobra).numero),
            OperacaoCorrecao.CancelarApropriacao(sobra.docEntry, sobra.docNum, sobra.valor),
            // deixa de ser VFEC: a nota volta a ter uma reclassificacao so
            OperacaoCorrecao.MudarCodigo(repetida.doc.transId, "AROU"),
            OperacaoCorrecao.Lancar("AROU", "Estorno reclass repetida ${repetida.doc.transId} NF ${nota.docNum}", nota.docNum!!, listOf(
                LinhaCorrecao(repetida.cliente.conta, true, nota.valor.dinheiro(), BigDecimal.ZERO),
                LinhaCorrecao(repetida.redutora.conta, true, BigDecimal.ZERO, nota.valor.dinheiro())))),
            Conclusao.CONCILIAR_ESTORNO,
            listOf("Conciliar o estorno com a reclassificação repetida ${repetida.doc.transId}, no cliente e na conta redutora"))
    }

    private fun spread(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA")
        require(foto.documentos.size == 2) { "A nota devia ter só a reclassificação" }
        val reclassificacao = foto.reclassificacao(foto.um("VFET"), nota.valor)
        require(reclassificacao.redutora.abertoDebito.igual(nota.valor)) { "A redutora da reclassificação não está em aberto" }
        return PlanoCorrecao(emptyList(), Conclusao.BAIXAR_COM_SPREAD, listOf(
            "Lançar a diferença de ${item.valor.reais()} na conta de perda",
            "Apropriar ${(nota.valor - item.valor).reais()} dos adiantamentos do contrato na NF ${nota.docNum}",
            "Conciliar a conta redutora com a reclassificação ${reclassificacao.doc.transId}"))
    }

    private fun Foto.parcelaAberta(adiantamento: DocumentoFoto, valor: BigDecimal): PartidaFoto {
        require(documentos.size == 1) { "Só o adiantamento devia estar na lista" }
        val abertas = partidas(adiantamento.transId).filter { it.parceiro && it.aberta }
        require(abertas.size == 1 && abertas.single().abertoDebito.igual(valor)) { "O adiantamento não está em aberto por ${valor.reais()}" }
        return abertas.single()
    }

    private fun pagoAMenor(item: CorrecaoPendencia): PlanoCorrecao {
        val adiantamento = item.esperado.um("ODPI")
        val parcela = item.esperado.parcelaAberta(adiantamento, item.valor)
        require(adiantamento.valor > LIMITE_CENTAVOS && item.centroCusto.size == 2) { "Adiantamento de centavos ou sem centro de custo" }
        return PlanoCorrecao(listOf(OperacaoCorrecao.Lancar("AROU", "Ajuste centavos adiantamento ${adiantamento.docNum}", adiantamento.docNum!!, listOf(
            LinhaCorrecao(CONTA_PERDA, false, item.valor.dinheiro(), BigDecimal.ZERO),
            LinhaCorrecao(parcela.conta, true, BigDecimal.ZERO, item.valor.dinheiro())))),
            Conclusao.CONCILIAR_ESTORNO, listOf("Conciliar o ajuste com o adiantamento ${adiantamento.docNum}, que fica pago"))
    }

    private fun naoPago(item: CorrecaoPendencia): PlanoCorrecao {
        val adiantamento = item.esperado.um("ODPI")
        item.esperado.parcelaAberta(adiantamento, item.valor)
        require(adiantamento.valor.igual(item.valor)) { "O adiantamento já tem pagamento" }
        return PlanoCorrecao(emptyList(), Conclusao.DEVOLVER_ADIANTAMENTO,
            listOf("Devolver o adiantamento ${adiantamento.docNum}, de ${item.valor.reais()}, que não foi pago"))
    }

    private fun semApropriacao(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA")
        require(foto.documentos.size == 2 && item.valor.igual(nota.valor)) { "A nota devia ter só a reclassificação" }
        val reclassificacao = foto.reclassificacao(foto.um("VFET", "VFEC"), nota.valor)
        require(!reclassificacao.cliente.aberta && reclassificacao.redutora.abertoDebito.igual(nota.valor)) {
            "A reclassificação não está só com a redutora em aberto"
        }
        return PlanoCorrecao(emptyList(), Conclusao.APROPRIAR, listOfNotNull(
            item.depoisDe.takeIf { it.isNotEmpty() }?.let { "Só depois de aplicar ${it.joinToString(", ")}" },
            "Apropriar ${nota.valor.reais()} dos adiantamentos do contrato na NF ${nota.docNum}",
            "Conciliar com a redutora da reclassificação ${reclassificacao.doc.transId}"))
    }

    /**
     * Mesmo resultado do "Vincular devolução" do contrato, num lote so. As linhas do cliente (credito da reclassificacao e
     * debito do VFDV) tambem sao conciliadas: a tela de vinculo concilia so a redutora.
     */
    private fun avulsa(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA")
        val devolucao = foto.um("ORIN")
        require(foto.documentos.size == 3 && devolucao.contrato in setOf(null, 0) && devolucao.valor.igual(nota.valor) &&
            item.valor.igual(nota.valor)) { "A devolução avulsa não é só desta nota e do mesmo valor" }
        require(foto.partidas(nota.transId).none { it.parceiro && it.aberta }) { "A nota não está fechada pela devolução" }
        val reclassificacao = foto.reclassificacao(foto.um("VFET"), nota.valor)
        require(reclassificacao.cliente.abertoCredito.igual(nota.valor) && reclassificacao.redutora.abertoDebito.igual(nota.valor)) {
            "A reclassificação não está toda em aberto"
        }
        return PlanoCorrecao(listOfNotNull(OperacaoCorrecao.VincularDevolucao(devolucao.docEntry, devolucao.docNum, item.contrato), marcar(nota),
            estornoReclassificacao(item.contrato, devolucao, reclassificacao)), Conclusao.CONCILIAR_ESTORNO,
            listOf("Conciliar o VFDV com a reclassificação ${reclassificacao.doc.transId}, no cliente e na conta redutora"))
    }

    private fun semReclassificacao(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA")
        val devolucao = foto.um("ORIN")
        require(foto.documentos.size == 2 && devolucao.marca == "1" && nota.valor.signum() == 0 && devolucao.valor.signum() == 0) {
            "A nota tem valor ou outro documento; precisa da devolução normal"
        }
        return PlanoCorrecao(listOfNotNull(OperacaoCorrecao.LiberarDevolucao(devolucao.docEntry, devolucao.docNum), marcar(nota)),
            Conclusao.NENHUMA, emptyList())
    }

    /**
     * A NF foi cancelada no SAP e a apropriacao dela continuou: o adiantamento parece usado e o credito da reclassificacao fica
     * em aberto no cliente. O adiantamento volta e a reclassificacao recebe o lancamento oposto, com data de hoje: o Cancel nativo
     * lancaria no mes da nota. Na conclusao ela passa a AROU, para nao contar mais como reclassificacao ativa; VFET a devolveria para
     * o estorno de NF cancelada ([br.andrew.sap.services.comercial.EstornoNotaCanceladaVendaFuturaService]). Se alguem ja a estornou, so a apropriacao sai.
     * A entrega que espera esse adiantamento e apropriada pela rotina, depois que o contrato sai da lista.
     */
    private fun entregaCancelada(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA_CANCELADA")
        require(foto.documentos("NOTA", "ORIN", "VFET", "VFDV", "AROU", "RECREDITO").isEmpty()) { "A nota cancelada tem outro documento ativo" }
        require(item.valor.igual(nota.valor) && foto.partidas(nota.transId).none { it.parceiro && it.aberta }) { "A nota cancelada não está fechada" }
        val apropriacao = foto.um("APROPRIACAO")
        foto.apropriacaoCompleta(apropriacao, nota.valor)
        val cancelar = OperacaoCorrecao.CancelarApropriacao(apropriacao.docEntry, apropriacao.docNum, apropriacao.valor)
        val linha = foto.partidas(apropriacao.transId).single { it.parceiro }
        if (foto.documentos("VFEC").isEmpty()) {
            require(linha.abertoCredito.igual(nota.valor) && linha.conciliacoes.isEmpty()) { "A apropriação não está toda em aberto na conta redutora" }
            return PlanoCorrecao(listOf(cancelar), Conclusao.NENHUMA, emptyList())
        }
        val reclassificacao = foto.reclassificacao(foto.um("VFEC"), nota.valor)
        require(reclassificacao.cliente.abertoCredito.igual(nota.valor)) { "O crédito da reclassificação não está todo em aberto no cliente" }
        return PlanoCorrecao(listOf(
            OperacaoCorrecao.CancelarConciliacao(foto.conciliacaoDaApropriacao(reclassificacao, apropriacao).numero),
            cancelar,
            OperacaoCorrecao.Lancar("AROU", "Estorno reclass ${reclassificacao.doc.transId} NF cancelada ${nota.docNum}", nota.docNum!!, listOf(
                LinhaCorrecao(reclassificacao.cliente.conta, true, nota.valor.dinheiro(), BigDecimal.ZERO),
                LinhaCorrecao(reclassificacao.redutora.conta, true, BigDecimal.ZERO, nota.valor.dinheiro())))),
            Conclusao.CONCILIAR_ESTORNO,
            listOf("Conciliar o estorno com a reclassificação ${reclassificacao.doc.transId}, no cliente e na conta redutora",
                "Tirar o código VFEC da reclassificação, que deixa de contar como ativa (se o mês dela estiver bloqueado, o SAP mantém o código)"))
    }

    /**
     * A NF foi cancelada no SAP antes de ser apropriada e a reclassificacao ficou em aberto. Conciliar as duas linhas dela entre si,
     * com data de hoje, faz o SAP lancar a transferencia entre as contas do cliente, tambem de hoje; o Cancel nativo lancaria no mes
     * da nota. Foi o que a contabilidade fez no contrato 510 (conciliacao 536716). A rotina de estorno pula lancamento conciliado.
     */
    private fun reclassificacaoDeEntregaCancelada(item: CorrecaoPendencia): PlanoCorrecao {
        val foto = item.esperado
        val nota = foto.um("NOTA_CANCELADA")
        require(foto.documentos.size == 2 && item.valor.igual(nota.valor) && foto.partidas(nota.transId).none { it.parceiro && it.aberta }) {
            "A nota cancelada devia ter só a reclassificação"
        }
        val r = foto.reclassificacao(foto.um("VFET"), nota.valor)
        require(r.cliente.abertoCredito.igual(nota.valor) && r.redutora.abertoDebito.igual(nota.valor)) { "A reclassificação não está toda em aberto" }
        return PlanoCorrecao(listOf(OperacaoCorrecao.Conciliar(false, listOf(r.redutora), listOf(r.cliente))), Conclusao.NENHUMA, emptyList())
    }

    /**
     * Contrato 22: a apropriacao [apropriacao] apontou para outra nota e foi conciliada com a reclassificacao da [nota], numa
     * [conciliacao] que tambem gerou a [transferencia] entre as contas do cliente.
     */
    class NotaErrada(val nota: DocumentoFoto, val vfet: Int, val apropriacao: DocumentoFoto, val saque: DocumentoFoto,
                     val conciliacao: ConciliacaoFoto, val transferencia: Int, val contas: Set<String>)

    fun lerNotaErrada(item: CorrecaoPendencia): NotaErrada {
        val foto = item.esperado
        val doc = foto.um("VFET")
        val notas = foto.documentos("NOTA")
        val nota = requireNotNull(notas.singleOrNull { it.docNum == doc.docNum }) { "A nota da reclassificação ${doc.transId} não está na lista" }
        require(notas.size == 2 && item.valor.igual(nota.valor)) { "Esperadas a nota certa e a errada, e o valor da certa" }
        val r = foto.reclassificacao(doc, nota.valor)
        val conciliacao = foto.conciliacoes.single { it.numero == requireNotNull(r.redutora.conciliacoes.singleOrNull()) { "A redutora não está em uma conciliação única" } }
        val apropriacao = foto.documentos("APROPRIACAO").singleOrNull { a -> foto.partidas(a.transId).any { conciliacao.numero in it.conciliacoes } }
        requireNotNull(apropriacao) { "A apropriação da conciliação ${conciliacao.numero} não foi identificada" }
        foto.apropriacaoCompleta(apropriacao, nota.valor)
        val saque = foto.documentos("SAQUE").single { it.transId == apropriacao.docEntry }
        val transferencia = (conciliacao.partidas.map { it.substringBefore('/').toInt() }.toSet() - doc.transId - apropriacao.transId).singleOrNull()
        require(transferencia != null && conciliacao.tipo == 0) { "A conciliação ${conciliacao.numero} não tem um lançamento de transferência só" }
        val credito = foto.partidas(apropriacao.transId).singleOrNull { it.parceiro }
        val adiantamento = foto.partidas(apropriacao.transId).singleOrNull { !it.parceiro }
        require(!r.cliente.aberta && credito != null && adiantamento != null && credito.conta == r.cliente.conta && credito.credito.igual(nota.valor)) {
            "A apropriação ${apropriacao.docNum} não creditou o cliente pelo total da nota"
        }
        return NotaErrada(nota, doc.transId, apropriacao, saque, conciliacao, transferencia,
            setOf(r.cliente.conta, r.redutora.conta, adiantamento.conta))
    }

    /** O SAP logo depois da etapa no cliente: a conciliacao sumiu e as linhas dela voltaram a ficar em aberto. O resto nao muda. */
    fun depoisDoCliente(item: CorrecaoPendencia): Foto {
        val numero = lerNotaErrada(item).conciliacao.numero
        return item.esperado.copy(conciliacoes = item.esperado.conciliacoes.filter { it.numero != numero }, partidas = item.esperado.partidas.map {
            if (numero !in it.conciliacoes) it
            else it.copy(abertoDebito = it.debito, abertoCredito = it.credito, conciliacoes = it.conciliacoes - numero)
        })
    }

    private fun notaErrada(item: CorrecaoPendencia): PlanoCorrecao {
        val e = lerNotaErrada(item)
        return PlanoCorrecao(listOf(
            OperacaoCorrecao.CancelarApropriacao(e.apropriacao.docEntry, e.apropriacao.docNum, e.apropriacao.valor),
            OperacaoCorrecao.Apropriar(e.nota, e.vfet, e.saque, item.valor.dinheiro())),
            Conclusao.CONCILIAR_APROPRIACAO, listOf("Conciliar a apropriação nova com a reclassificação ${e.vfet}, na conta redutora",
                "Conferir que os três lançamentos de hoje se anulam em cada conta"))
    }

    private fun status(item: CorrecaoPendencia): PlanoCorrecao {
        val atual = item.esperado.statusContrato
        require(atual != null && ((item.statusNovo == "aberto" && atual in setOf("entregue", "concluido")) ||
            (item.statusNovo == "entregue" && atual == "aberto"))) { "Mudança de situação fora da regra" }
        return PlanoCorrecao(emptyList(), Conclusao.REVISAR_STATUS,
            listOf("Mudar a situação do contrato de $atual para ${item.statusNovo}, se as entregas confirmarem"))
    }

    /** Trocada pela conta de venda-futura.conta-perda-spread ao gravar. */
    const val CONTA_PERDA = "conta de perda"

    /** Mesmo memo do EstornoReclassificacaoVendaFuturaService: a devolucao do portal acha o VFDV por ele. */
    fun memoVfdv(contrato: Int, devolucao: String?) = "Reclassificação Devolução venda futura [$contrato]. NF Num $devolucao"
}
