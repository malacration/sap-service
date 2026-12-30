package br.andrew.sap.schedules.futura

import JournalEntry
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.services.comercial.CodigoReclassificacao
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.EntregaJaApropriadaException
import br.andrew.sap.services.comercial.IntegridadeContratoVendaFutura
import br.andrew.sap.services.comercial.ListaCorrecaoPendencias
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit


@Component
@Profile("!test")
@ConditionalOnProperty(value = [
    "venda-futura.adiantamento-item",
    "venda-futura.conta-controle"], matchIfMissing = false)
class ConciliacaoVendaFuturaSchedule(
    val journalEntriesService : JournalEntriesService,
    val inoviceService : InvoiceService,
    val sobraAdiantamentoService: SobraAdiantamentoVendaFuturaService,
    /** Lista fixa da "Correcao de pendencias": obrigatoria, sem ela a aplicacao nao sobe. */
    val listaCorrecao: ListaCorrecaoPendencias,
    @Value("\${venda-futura.filiais:-2}") val filiais : List<Int>) {

    val logger: Logger = LoggerFactory.getLogger(ConciliacaoVendaFuturaSchedule::class.java)


    /** Trava do contrato (a mesma da devolucao do portal): obrigatoria, sem ela a aplicacao nao sobe. */
    @Autowired
    lateinit var trava: TravaContratoVendaFutura

    /** Leitura no HANA para ver devolucoes da entrega. Opcional so para os testes que montam o schedule na mao. */
    @Autowired(required = false)
    var odbc: br.andrew.sap.services.odbc.OdbcClient? = null

    @Autowired
    lateinit var conciliacaoDevolucao: br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService

    @Autowired(required = false)
    var apropriacaoDevolucao: ApropriacaoDevolucaoService? = null

    @Autowired(required = false)
    var integridade: IntegridadeContratoVendaFutura? = null

    /** O rotulo do lancamento nao muda em mes bloqueado: aqui vem o codigo que vale. */
    private fun divergentes() = odbc?.let { CodigoReclassificacao.divergentes(it) }.orEmpty()

    /** VFET a apropriar: sem as ja apropriadas de mes bloqueado, e com as de rotulo VFEC cuja apropriacao foi desfeita. */
    internal fun reclassificacoesAbertas(): List<JournalEntry> {
        val divergentes = divergentes()
        val pelaEtiqueta = journalEntriesService.getAll(JournalEntry::class.java, Filter(
            Predicate("TransactionCode", TransactionCodeTypes.VFET, Condicao.EQUAL),
            Predicate("TaxDate", "2024-12-04", Condicao.GREAT),
        )).filter { it.JdtNum !in divergentes }
        val reabertas = divergentes.filterValues { it.aberta && it.codigo == TransactionCodeTypes.VFET.toString() }.keys
            .map { journalEntriesService.getById(it).tryGetValue<JournalEntry>() }
        return pelaEtiqueta + reabertas
    }

    /** Ultimo motivo avisado por nota: o mesmo caso volta a cada 15 minutos e so a mudanca interessa no log. */
    private val avisadas = ConcurrentHashMap<Int, String>()

    private fun avisarUmaVez(invoice: Invoice, motivo: String) {
        if (avisadas.put(invoice.docEntry ?: return, motivo) != motivo)
            logger.warn("Entrega NF {} do contrato [{}]: {}", invoice.docNum, invoice.U_venda_futura, motivo)
    }

    /** Latest active SAP return gives the same idempotency key as ReclassificacaoEntregaVendaFuturaSchedule. */
    private fun ultimaDevolucao(nota: Int): Int? {
        val consulta = checkNotNull(odbc) { "Consulta ODBC de devolucoes indisponivel" }
        val rows = consulta.consultar(
            br.andrew.sap.services.odbc.SqlResource.carregar("odbc/devolucao-entrega-total-devolvido.sql"),
            mapOf("nota" to nota), 2
        ).rows
        return rows.singleOrNull()?.get("UltimaDevolucao")?.toString()?.toBigDecimal()?.intValueExact()
    }

    private fun devolucaoDoPortalPendente(contrato: Int, nota: Int): Boolean =
        checkNotNull(odbc) { "Consulta ODBC de devolucoes indisponivel" }.consultar(
            br.andrew.sap.services.odbc.SqlResource.carregar("odbc/devolucao-entrega-portal-pendente.sql"),
            mapOf("contrato" to contrato, "nota" to nota), 1).rows.isNotEmpty()

    /**
     * Saldo de uma nota com devolucao parcial feita no SAP, inclusive antes desta versao. So lanca quando o contrato
     * inteiro fica integro depois ([IntegridadeContratoVendaFutura]); senao fica para "Correcao de pendencias". A nota
     * de contrato que esta na lista da correcao nem chega aqui ([apropriarNaTrava]).
     */
    private fun reapropriarSaldoDevolvido(invoice: Invoice, journal: JournalEntry, verificar: () -> Unit) {
        val servico = checkNotNull(apropriacaoDevolucao) { "Servico de apropriacao de devolucao indisponivel" }
        val conferencia = checkNotNull(integridade) { "Conferencia de integridade do contrato indisponivel" }
        val nota = invoice.docEntry ?: throw IllegalStateException("Nota sem DocEntry")
        val contrato = invoice.U_venda_futura ?: throw IllegalStateException("Nota sem contrato")
        // Como no estorno(): a devolucao do portal que parou no meio termina por ela mesma, que sabe de quais adiantamentos sacar primeiro
        if (devolucaoDoPortalPendente(contrato, nota)) return avisarUmaVez(invoice,
            "a devolucao pelo portal parou no meio; termine por ela (Conferir devolucao). Saldo nao reapropriado pela rotina")
        val devolucao = ultimaDevolucao(nota)
            ?: return avisarUmaVez(invoice, "marcada como devolvida, mas nao ha ORIN ativa baseada nela; confira no SAP")
        val problemas = conferencia.problemas(contrato, nota, listaCorrecao::contemNota)
        if (problemas.isNotEmpty()) return avisarUmaVez(invoice,
            "saldo da devolucao nao reapropriado, o contrato nao ficaria integro: ${problemas.joinToString("; ")}")
        val resultado = servico.fecharRedutora(
            invoice, journal.JdtNum ?: throw IllegalStateException("VFET sem TransId"), "SAP-ORIN-$devolucao",
            emptyList(), devolucao.toString(), { TransactionCodeTypes.VFET.toString() }, verificar
        )
        if (resultado.avisos.isEmpty()) avisadas.remove(nota) else avisarUmaVez(invoice, resultado.avisos.joinToString("; "))
    }

    /**
     * Apropria sob a trava do contrato, sem esperar: contrato ocupado fica para a proxima rodada. A
     * devolucao do portal desfaz a apropriacao e reapropria o saldo dentro da mesma trava; sem ela, o
     * schedule podia entregar o adiantamento liberado a outra nota no meio da operacao.
     *
     * A nota e o VFET foram lidos antes da trava: dentro dela confere de novo. Uma devolucao que terminou
     * nesse intervalo marca a nota (U_vf_estornada) e pode ter deixado o VFET sem apropriacao, e apropriar
     * o total aqui consumiria o adiantamento da mercadoria devolvida.
     */
    internal fun apropriarNaTrava(invoice: Invoice, journalReclassificado: JournalEntry) {
        val contrato = invoice.U_venda_futura
        if (listaCorrecao.contemNota(invoice.docEntry ?: throw IllegalStateException("Nota sem DocEntry")) ||
            (contrato != null && listaCorrecao.contemContrato(contrato)))
            return avisarUmaVez(invoice, "contrato na lista da Correcao de pendencias; a rotina automatica nao mexe nele")
        if (contrato == null) {
            if (invoice.U_vf_estornada == 1) {
                logger.warn("Entrega NF {} marcada como devolvida sem contrato; apropriacao do saldo adiada", invoice.docNum)
                return
            }
            sobraAdiantamentoService.apropriar(invoice, journalReclassificado)
            return
        }
        try {
            trava.executar(contrato) { verificar ->
                val atual = inoviceService.getById(invoice.docEntry!!).tryGetValue<Invoice>()
                if (atual.Cancelled == Cancelled.tYES) {
                    logger.info("Entrega NF {} do contrato [{}] foi cancelada; apropriacao automatica nao feita",
                        invoice.docNum, contrato)
                    return@executar
                }
                val lancamento = journalEntriesService.getById(journalReclassificado.JdtNum!!).tryGetValue<JournalEntry>()
                // rotulo VFET ja apropriado e recusado por ApropriacaoVendaFuturaService.retomar; so o outro caso precisa da consulta
                val vfet = TransactionCodeTypes.VFET.toString()
                val codigo = if (lancamento.TransactionCode == vfet) vfet
                    else divergentes()[lancamento.JdtNum]?.codigo ?: lancamento.TransactionCode
                if (codigo != vfet) {
                    logger.info("Reclassificacao {} da NF {} deixou de ser VFET ({}); apropriacao automatica nao feita",
                        journalReclassificado.JdtNum, invoice.docNum, codigo)
                    return@executar
                }
                if (atual.U_vf_estornada == 1) {
                    reapropriarSaldoDevolvido(atual, lancamento, verificar)
                    return@executar
                }
                // a devolucao feita no SAP so marca a nota quando o estorno() roda: ate la, apropriar o total consumiria
                // adiantamento da mercadoria que voltou
                if (conciliacaoDevolucao.temDevolucaoAtiva(atual.docEntry!!)) {
                    logger.info("Entrega NF {} do contrato [{}] tem devolucao ainda nao processada; apropriacao automatica adiada",
                        invoice.docNum, contrato)
                    return@executar
                }
                verificar()
                sobraAdiantamentoService.apropriar(atual, journalReclassificado)
            }
        } catch (e: ContratoOcupadoException) {
            logger.debug("Contrato {} ocupado; apropriacao da NF {} fica para a proxima rodada", contrato, invoice.docNum)
        }
    }

    @Scheduled(fixedDelay = 15, timeUnit = TimeUnit.MINUTES)
    fun execute() {
        reclassificacoesAbertas()
            .filter { filiais.contains(it.getFilial())}
            .forEach { journalReclassificado ->
                try {
                    val ref = journalReclassificado.Reference
                        ?.toIntOrNull()
                        ?: throw Exception("Nao tem numero de referencia. ${journalReclassificado.JdtNum}")
                    // Nota cancelada nao e apropriada: o estorno do VFET dela (reclassificacao-nota-cancelada) pode
                    // ainda nao ter rodado, e a TN 7 nao olha o cancelamento da entrega.
                    val invoiceFilter = Filter(
                        Predicate("U_venda_futura", 0, Condicao.GREAT),
                        Predicate("U_entrega_vf", "1", Condicao.EQUAL),
                        Predicate("Cancelled", Cancelled.tNO, Condicao.EQUAL),
                        Predicate("DocNum", ref, Condicao.EQUAL)
                    )
                    // DocNum se repete entre series/filiais: so a nota cujo memo de reclassificacao e o
                    // deste lancamento e a entrega dele (mesma chave da trava no SAP).
                    inoviceService.get(invoiceFilter).tryGetValues<Invoice>()
                        .filter { memoReclassificacaoEntrega(it) == journalReclassificado.memo }
                        .forEach { invoice ->
                        // adiantamento que nao cobre a nota fica para a baixa com spread; a sobra fica no
                        // adiantamento do cliente
                        apropriarNaTrava(invoice, journalReclassificado)
                    }
                }catch (e : EntregaJaApropriadaException){
                    logger.warn("Reclassificacao sem apropriacao a fazer - estornar o lancamento a mais. {}", e.message)
                }catch (e : Exception){
                    logger.error("Erro no processamento da conciliação da venda futura! OJDT ${journalReclassificado.JdtNum}",e)
                }
        }
    }
}
