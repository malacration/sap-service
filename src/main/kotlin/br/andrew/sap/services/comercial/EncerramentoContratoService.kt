package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.descricao
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato
import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.comercial.operacao.AndamentoOperacao
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.comercial.troca.ReservasRetiradaVendaFutura
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.security.liberacao.Solicitante
import org.springframework.stereotype.Service
import java.math.BigDecimal

data class AdiantamentoEncerramento(val docEntry: Int, val docNum: Int, val vencimento: String, val valor: BigDecimal)
data class PreviaEncerramento(val contrato: Int, val status: Status, val devolver: List<AdiantamentoEncerramento>, val bloqueios: List<String>,
                              /** Nao impedem; a tela mostra na confirmacao. */ val avisos: List<String> = listOf())

/**
 * "Encerrar" (cancelar) o contrato. Os adiantamentos em aberto e sem pagamento sao devolvidos aqui mesmo, cada um com o
 * boleto ja cancelado no banco, e so depois o contrato vira cancelado (decisao do usuario de 2026-12-21).
 *
 * Uma trava so do comeco ao fim, e tudo conferido antes da primeira gravacao. Se parar no meio, repetir continua: o que
 * ja foi devolvido saiu do contrato, e o status e o ultimo passo.
 */
@Service
class EncerramentoContratoService(
    private val contratos: ContratoVendaFuturaService,
    private val classificacao: AdiantamentoContratoService,
    private val devolucao: DevolucaoAdiantamentoService,
    private val invoices: InvoiceService,
    private val pedidos: OrdersService,
    private val reservas: ReservasRetiradaVendaFutura,
    private val saldo: SaldoContratoVendaFuturaService,
    private val trava: TravaContratoVendaFutura,
    private val integridade: IntegridadeContratoVendaFutura,
    private val decisao: BloqueioDecisaoContrato,
) {
    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    /** A tela chama por [PreviaEncerramentoNoPrazo]. */
    fun previa(id: Int): PreviaEncerramento {
        val classificados = Leitura { classificacao.classificar(id) }
        val entregue = Leitura { saldo.tudoEntregue(id) }
        val contrato = contratos.getById(id).tryGetValue<Contrato>()
        val lista = classificados.ler()
        val abertos = emAberto(lista)
        // Tudo de uma vez, para o usuario nao descobrir um impedimento por tentativa. O banco e a parte lenta: corre junto com as outras
        val pix = Leitura { classificacao.avisosDoPix(id, abertos.map { it.DocEntry }) }
        val banco = if (abertos.isEmpty()) null else Leitura { devolucao.bloqueiosDoBanco(abertos, contrato.U_filial) }
        val bloqueios = bloqueios(contrato, id, lista) { entregue.ler() } + banco?.ler().orEmpty()
        return PreviaEncerramento(id, contrato.U_status,
            abertos.map { AdiantamentoEncerramento(it.DocEntry, it.DocNum, it.vencimento().toString(), it.DocTotal) },
            bloqueios, pix.ler())
    }

    fun encerrado(id: Int) = contratos.getById(id).tryGetValue<Contrato>().U_status == Status.cancelado

    /** [devolverAbertos] = false: rota antiga, sincrona, que nao cabe no tempo do proxy com devolucoes. */
    fun executar(id: Int, solicitante: Solicitante, devolverAbertos: Boolean = true): List<DocumentoGerado> {
        val andamento = AndamentoOperacao()
        try {
            trava.executar(id) { verificar ->
                val contrato = contratos.getById(id).tryGetValue<Contrato>()
                if (contrato.U_status == Status.cancelado) return@executar
                val lista = classificacao.classificar(id)
                val abertos = emAberto(lista)
                val bloqueios = bloqueios(contrato, id, lista) { saldo.tudoEntregue(id) }
                if (bloqueios.isNotEmpty()) throw SituacaoRecusadaException(bloqueios.joinToString("; "))
                if (!devolverAbertos && abertos.isNotEmpty()) throw SituacaoRecusadaException(
                    "Existem adiantamentos em aberto. Atualize a página para encerrar o contrato com a devolução deles.")
                abertos.forEach { devolucao.conferir(id, it.DocEntry) }
                abertos.forEach {
                    andamento.documentos += andamento.gravar { devolucao.executarSobTrava(id, it.DocEntry, solicitante, verificar) }
                }
                verificar()
                andamento.gravar { contratos.update("{\"U_status\": \"cancelado\"}", id.toString()) }
                historico?.registrar(id, TipoEventoContrato.CANCELADO, detalhe = "Situação anterior: ${contrato.U_status.descricao()}" +
                    if (abertos.isEmpty()) "" else "; adiantamentos devolvidos: ${abertos.joinToString { it.DocNum.toString() }}")
            }
        } catch (e: Exception) {
            throw andamento.falha(e, "Repita o encerramento para concluir.")
        }
        return andamento.documentos
    }

    private fun emAberto(lista: List<AdiantamentoContrato>) =
        lista.filter { it.classe() == ClasseAdiantamento.ABERTO && it.DocStatus == "O" }

    /** O que o cliente pagou (ou ganhou de credito) e nenhuma nota usou: cancelar deixaria esse valor sem contrato. */
    private fun semUso(a: AdiantamentoContrato): Boolean = when (a.classe()) {
        ClasseAdiantamento.PAGO, ClasseAdiantamento.PARCIAL -> true
        ClasseAdiantamento.APROPRIADO -> a.DocTotal > a.Apropriado // nem centavos: sao do cliente
        ClasseAdiantamento.ABERTO -> a.DocStatus != "O"
        ClasseAdiantamento.CANCELADO, ClasseAdiantamento.DEVOLVIDO -> false
    }

    private fun bloqueios(contrato: Contrato, id: Int, lista: List<AdiantamentoContrato>, tudoEntregue: () -> Boolean): List<String> {
        val bloqueios = mutableListOf<String>()
        decisao.motivo(id)?.let { bloqueios += "$it." }
        val encerrado = saldo.bloqueio(contrato)
        if (encerrado != null) bloqueios += encerrado
        // Cancelado, ele sairia das rotinas que o concluem e que o reabrem se uma entrega voltar. Pelo saldo, e nao pelo status, que atrasa
        else if (tudoEntregue()) bloqueios += "O contrato já foi entregue por completo; ele será concluído, não cancelado."
        // A cotacao antes do pedido: a conversao cria o pedido antes de fechar a cotacao
        if (reservas.existem(id)) bloqueios += "Existe cotação ou autorização de retirada pendente para este contrato."
        if (pedidos.getByContrato(contrato).hasContent()) bloqueios += "Existem entregas programadas para este contrato."
        if (invoices.get(Filter(Predicate("U_venda_futura", id, Condicao.EQUAL),
                Predicate("DocumentStatus", DocumentStatus.bost_Open, Condicao.EQUAL))).tryGetValues<Invoice>().isNotEmpty())
            bloqueios += "Existem entregas que não foram conciliadas."
        // Sem isto, devolver o adiantamento em aberto deixaria a mercadoria entregue sem nada que a cobre. Depois da nota aberta,
        // nunca antes nem junto: o VFET que a fecha entre as duas leituras ja aparece aqui.
        val devidas = integridade.entregasACobrar(id)
        val devido = devidas.fold(BigDecimal.ZERO) { t, n -> t + n.aCobrar }
        // Centavos (contrato 727, R$ 0,01) o portal nao tem como quitar: ate o residuo absorvido, no contrato todo, nao impedem
        if (devido > RESIDUO_ABSORVIDO) {
            // A que voltou inteira nao se cobra: falta so conciliar o VFET com o estorno da devolucao (contrato 669)
            val (devolvidas, semApropriacao) = devidas.partition { it.devolvidaInteira }
            if (semApropriacao.isNotEmpty())
                bloqueios += "Há entregas sem apropriação (${semApropriacao.fold(BigDecimal.ZERO) { t, n -> t + n.aCobrar }.emReais()}, " +
                    "NF ${semApropriacao.joinToString { it.docNum }}); quite ou aproprie antes de encerrar."
            devolvidas.forEach { bloqueios += "A devolução da NF ${it.docNum} ainda não foi conciliada; procure o financeiro." }
        }
        lista.filter { semUso(it) }.forEach {
            bloqueios += "O adiantamento Nº ${it.DocNum} tem valor pago que nenhuma entrega usou; procure o financeiro."
        }
        return bloqueios
    }

    companion object {
        fun operacao(contrato: Int) = "encerrar-$contrato"
    }
}
