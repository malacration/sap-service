package br.andrew.sap.schedules.pix

import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.uzzipay.detalheFalhaPix
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Cancela o boleto da parcela de adiantamento de contrato quitada por PIX. O que falta fazer é lido do SAP e do BankPlus a cada
 * rodada, então sobrevive a reinício. O pedido de cancelamento não encerra nada: só a situação gravada pelo BankPlus encerra. Passadas
 * [ESPERA] do primeiro pedido aceito sem ela mudar, avisa a cobrança uma vez e passa a pedir de novo só nesse intervalo. Se nenhum
 * pedido for aceito, avisa [ESPERA] depois da primeira tentativa e segue tentando a cada rodada. Boleto em "Aguardando Cancelamento" conta
 * como pedido aceito, até por outra pessoa: só espera e avisa, sem pedir de novo.
 */
@Component
@ConditionalOnProperty(value = ["pix.schedule.enable"], havingValue = "true", matchIfMissing = false)
class BoletoAposPixSchedule(
    private val odbc: OdbcClient,
    private val boletos: BankPlusService,
    private val travas: TravaContratoVendaFutura,
    private val historico: HistoricoContratoService,
) {
    private val logger = LoggerFactory.getLogger(BoletoAposPixSchedule::class.java)
    internal var agora: () -> Instant = Instant::now
    /** Tentativas e pedidos aceitos nesta execução do programa. Um reinício só recomeça a contagem. */
    private val pedidos = ConcurrentHashMap<Pair<Int, Int>, Pedidos>()

    @Scheduled(fixedDelayString = "\${pix.schedule.delay-minutes:5}", timeUnit = TimeUnit.MINUTES)
    fun executar() {
        val pendentes = pendentes()
        pedidos.keys.retainAll(pendentes.map { it.adiantamento to it.parcela }.toSet())
        pendentes.forEach { linha ->
            try {
                travas.executar(linha.contrato) { verificar ->
                    pendentes(linha.adiantamento)
                        .filter { it.contrato == linha.contrato && it.parcela == linha.parcela }
                        .forEach {
                            when {
                                it.revisar -> avisarCobranca(it, "o boleto segue ativo")
                                it.aguardando -> esperarConfirmacao(it)
                                else -> tratarAtivo(it, verificar)
                            }
                        }
                }
            } catch (_: ContratoOcupadoException) {
                // A próxima rodada relê o boleto.
            } catch (e: Exception) {
                logger.warn("Boleto do adiantamento {}, parcela {}, segue ativo após o PIX: {}",
                    linha.adiantamento, linha.parcela, detalheFalhaPix(e))
            }
        }
    }

    private fun tratarAtivo(linha: Pendente, verificar: () -> Unit) {
        val chave = linha.adiantamento to linha.parcela
        val anterior = pedidos.getOrPut(chave) { Pedidos(agora()) }
        if (anterior.primeiro != null) {
            val atrasado = passouEspera(anterior.primeiro)
            if (atrasado && !linha.avisado) avisarCobranca(linha, NAO_CONFIRMADO)
            if ((atrasado || linha.avisado) && !passouEspera(anterior.ultimo!!)) return
        }
        try {
            cancelar(linha, verificar)
        } catch (e: Exception) {
            // não conta como pedido aceito: a próxima rodada tenta de novo
            if (anterior.primeiro == null && !linha.avisado && passouEspera(anterior.tentativa))
                avisarCobranca(linha, "não foi possível pedir ao BankPlus o cancelamento do boleto")
            throw e
        }
        agora().let { pedidos[chave] = anterior.copy(primeiro = anterior.primeiro ?: it, ultimo = it) }
    }

    private fun esperarConfirmacao(linha: Pendente) {
        val pedido = pedidos.compute(linha.adiantamento to linha.parcela) { _, anterior ->
            if (anterior?.primeiro != null) anterior
            else agora().let { Pedidos(anterior?.tentativa ?: it, primeiro = it, ultimo = it) }
        }!!
        if (!linha.avisado && passouEspera(pedido.primeiro!!)) avisarCobranca(linha, NAO_CONFIRMADO)
    }

    private fun passouEspera(desde: Instant) = Duration.between(desde, agora()) >= ESPERA

    private fun cancelar(linha: Pendente, verificar: () -> Unit) {
        val ativos = boletos.getBoletosBy(linha.filial.toString(), linha.adiantamento.toString(),
            OrigemBoletoEnum.adiantamento, comPrazo = true)
            .filter { it.numeroDaParcela == linha.parcela && it.statusDescricao?.trim()?.lowercase() in CANCELAVEIS }
        check(ativos.isNotEmpty()) { "O BankPlus não devolveu o boleto" }
        ativos.forEach {
            verificar()
            boletos.cancelarBoleto(it, comPrazo = true)
        }
        logger.info("Boleto do adiantamento {}, parcela {}: cancelamento pedido ao BankPlus após o PIX",
            linha.adiantamento, linha.parcela)
    }

    /** O Code do evento é fixo e a consulta o procura: o aviso sai uma vez por parcela. */
    private fun avisarCobranca(linha: Pendente, motivo: String) {
        logger.warn("Cobrança: revisar o boleto do adiantamento {}, parcela {}, que recebeu PIX: {}",
            linha.adiantamento, linha.parcela, motivo)
        historico.registrar(linha.contrato, TipoEventoContrato.PIX_BOLETO_REVISAR,
            DocumentoEvento("ODPI", linha.adiantamento, linha.numero),
            detalhe = "Parcela ${linha.parcela} recebeu PIX e $motivo. Conferir o saldo antes de cobrar.",
            chave = "${TipoEventoContrato.PIX_BOLETO_REVISAR}-${linha.adiantamento}-${linha.parcela}", naHora = true)
    }

    private fun pendentes(adiantamento: Int = 0): List<Pendente> =
        odbc.consultar(SqlResource.carregar("odbc/pix-boletos-adiantamento-pendentes.sql"),
            mapOf("adiantamento" to adiantamento), 1000).rows.map {
            fun numero(campo: String) = it[campo].toString().toBigDecimal().intValueExact()
            Pendente(numero("Adiantamento"), numero("Numero"), numero("Filial"), numero("Contrato"),
                numero("Parcela"), numero("Revisar") == 1, numero("Avisado") == 1, numero("Aguardando") == 1)
        }

    private data class Pendente(
        val adiantamento: Int, val numero: Int, val filial: Int, val contrato: Int, val parcela: Int, val revisar: Boolean,
        val avisado: Boolean, val aguardando: Boolean
    )

    /** [tentativa]: a primeira, aceita ou não. [primeiro] e [ultimo]: só pedidos aceitos. */
    private data class Pedidos(val tentativa: Instant, val primeiro: Instant? = null, val ultimo: Instant? = null)

    private companion object {
        val ESPERA: Duration = Duration.ofHours(6)
        const val NAO_CONFIRMADO = "o cancelamento do boleto, já pedido ao BankPlus, não foi confirmado"
        val CANCELAVEIS = setOf("gerado", "remessa", "confirmado")
    }
}
