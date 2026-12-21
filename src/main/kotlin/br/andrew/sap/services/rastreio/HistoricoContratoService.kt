package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.comercial.troca.PreviaTroca
import br.andrew.sap.infrastructure.json.JacksonMappers
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import br.andrew.sap.services.security.AuthService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** @AR_CF_EVENTO no Service Layer (UDO master data criado em RastreioContratoConfiguration). */
@Service
class EventoContratoService(env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService) :
    EntitiesService<EventoContrato>(env, restTemplate, authService) {
    override fun path(): String = "/b1s/v1/AR_CF_EVENTO"
}

/**
 * Historico do contrato de venda futura: uma linha em @AR_CF_EVENTO por acao feita pelo portal (ou pelo
 * sistema, como a mudanca de situacao pelo schedule).
 *
 * Melhor esforco: [registrar] nunca lanca. Quem chama registra DEPOIS do sucesso confirmado da operacao
 * (nunca dentro do changeset do $batch: uma linha de historico recusada desfaria a operacao). A gravacao
 * vai para uma thread propria pequena; quem, quando e o que sao lidos na hora da chamada, na thread do
 * pedido, onde o usuario logado existe.
 *
 * Evento de documento tem Code fixo (tipo + documento): a nova tentativa de uma operacao idempotente nao
 * duplica a linha, o SAP recusa o segundo POST e isso so vira log.
 */
@Service
class HistoricoContratoService(private val eventos: EventoContratoService) {
    private val logger = LoggerFactory.getLogger(HistoricoContratoService::class.java)

    /** Uma thread e fila limitada: o historico nunca segura o pedido nem acumula memoria sem fim. */
    internal var executor: Executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(1000),
        { Thread(it, "historico-contrato").apply { isDaemon = true } },
        { _, _ -> logger.error("Historico do contrato: fila cheia, evento descartado") })

    fun registrar(
        contrato: Int?,
        tipo: TipoEventoContrato,
        documento: DocumentoEvento? = null,
        valor: BigDecimal? = null,
        detalhe: String? = null,
        freteAntes: BigDecimal? = null,
        freteDepois: BigDecimal? = null,
        autor: IdentidadePortal? = null,
        chave: String? = null,
    ) {
        try {
            if (contrato == null || contrato <= 0) return
            val evento = montar(contrato, tipo, documento, valor, detalhe, freteAntes, freteDepois,
                autor ?: CarimboPortal.atual() ?: SISTEMA, chave)
            executor.execute { gravar(evento) }
        } catch (e: Exception) {
            logger.error("Historico do contrato {}: evento {} nao registrado", contrato, tipo, e)
        }
    }

    /**
     * NOTA_EMITIDA para cada nota de contrato (U_venda_futura) criada num $batch ja confirmado. Le o corpo
     * que o SAP devolveu do POST; o que nao for nota de contrato e ignorado.
     */
    fun registrarNotasEmitidas(respostas: List<BatchResponse>, detalhe: String?) {
        try {
            respostas.filter { it.success && !it.body.isNullOrBlank() }
                .mapNotNull { runCatching { leitor.readValue(it.body, NotaGerada::class.java) }.getOrNull() }
                .filter { it.DocObjectCode == "oInvoices" && (it.U_venda_futura ?: 0) > 0 && it.DocEntry != null }
                .forEach {
                    registrar(it.U_venda_futura, TipoEventoContrato.NOTA_EMITIDA, DocumentoEvento("OINV", it.DocEntry, it.DocNum),
                        valor = it.DocTotal, detalhe = detalhe)
                }
        } catch (e: Exception) {
            logger.error("Historico do contrato: notas emitidas nao registradas", e)
        }
    }

    /**
     * Troca de produtos ja gravada (o $batch voltou sem erro): TROCA com a diferenca e o frete antes/depois,
     * ADIANTAMENTO_DEVOLVIDO para cada adiantamento que a previa confirmada devolvia e SALDO_EMITIDO para
     * cada adiantamento que o SAP criou no batch.
     */
    fun registrarTroca(previa: PreviaTroca, pedido: PedidoTroca, respostas: List<BatchResponse>?) {
        try {
            val contrato = previa.contrato
            val gerados = (respostas ?: listOf()).filter { it.success && !it.body.isNullOrBlank() }
                .mapNotNull { runCatching { leitor.readValue(it.body, NotaGerada::class.java) }.getOrNull() }
                .filter { it.DocEntry != null }
            val chave = chaveTroca(contrato, previa.assinatura, previa.boletosCancelar.mapNotNull { it.docEntry },
                gerados.map { "${it.DocObjectCode}:${it.DocEntry}" }, pedido.liberacoes.orEmpty(),
                listOf(previa.produtosAtual, previa.produtosNovo, previa.diferencaProdutos, previa.freteAtual,
                    previa.freteNovo, previa.diferencaFrete, previa.diferencaTotal) +
                    previa.boletosCancelar.map { it.valor } + previa.boletosEmitir.map { it.valor } + gerados.mapNotNull { it.DocTotal })
            registrar(contrato, TipoEventoContrato.TROCA, valor = previa.diferencaTotal, detalhe = detalheTroca(pedido),
                freteAntes = previa.freteAtual, freteDepois = previa.freteNovo, chave = chave)
            previa.boletosCancelar.filter { it.docEntry != null }.forEach {
                registrar(contrato, TipoEventoContrato.ADIANTAMENTO_DEVOLVIDO, DocumentoEvento("ODPI", it.docEntry, it.docNum),
                    valor = it.valor, detalhe = "Devolvido pela troca de produtos")
            }
            gerados.filter { it.DocObjectCode == "oDownPayments" }
                .forEach {
                    registrar(contrato, TipoEventoContrato.SALDO_EMITIDO, DocumentoEvento("ODPI", it.DocEntry, it.DocNum),
                        valor = it.DocTotal, detalhe = "Emitido pela troca de produtos")
                }
        } catch (e: Exception) {
            logger.error("Historico do contrato {}: troca nao registrada", previa.contrato, e)
        }
    }

    fun listar(contrato: Int): List<EventoContrato> =
        eventos.getAll(EventoContrato::class.java, Filter(Predicate("U_Contrato", contrato, Condicao.EQUAL)))
            .sortedWith(compareBy({ it.U_Data }, { it.U_Hora }, { it.Code }))

    internal fun montar(
        contrato: Int, tipo: TipoEventoContrato, documento: DocumentoEvento?, valor: BigDecimal?, detalhe: String?,
        freteAntes: BigDecimal?, freteDepois: BigDecimal?, autor: IdentidadePortal, chave: String?,
    ): EventoContrato {
        val agora = CarimboPortal.agora()
        return EventoContrato(
            Code = codigo(tipo, documento, chave, contrato),
            Name = tipo.name,
            U_Contrato = contrato,
            U_Tipo = tipo.name,
            U_Nome = autor.nome.take(100),
            U_Usuario = autor.usuario.take(100),
            U_EmpId = autor.empId,
            U_SlpCode = autor.slpCode,
            U_Email = autor.email?.take(100),
            U_Data = agora.toLocalDate().toString(),
            U_Hora = agora.toLocalTime().format(HORA),
            U_DocTipo = documento?.tipo,
            U_DocEntry = documento?.docEntry,
            U_DocNum = documento?.docNum,
            U_Valor = valor?.toDouble(),
            U_FreteAntes = freteAntes?.toDouble(),
            U_FreteDepois = freteDepois?.toDouble(),
            U_Detalhe = detalhe?.trim()?.ifEmpty { null }?.take(254),
        )
    }

    private fun gravar(evento: EventoContrato) {
        try {
            eventos.save(evento)
        } catch (e: HttpClientErrorException) {
            if (repetido(e.responseBodyAsString))
                logger.info("Historico do contrato {}: evento {} ja registrado", evento.U_Contrato, evento.Code)
            else
                logger.error("Historico do contrato {}: evento {} nao gravado: {}", evento.U_Contrato, evento.Code,
                    e.responseBodyAsString, e)
        } catch (e: Exception) {
            if (repetido(e.message))
                logger.info("Historico do contrato {}: evento {} ja registrado", evento.U_Contrato, evento.Code)
            else
                logger.error("Historico do contrato {}: evento {} nao gravado", evento.U_Contrato, evento.Code, e)
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    internal class NotaGerada(
        @JsonProperty("DocObjectCode") val DocObjectCode: String? = null,
        @JsonProperty("DocEntry") val DocEntry: Int? = null,
        @JsonProperty("DocNum") val DocNum: Int? = null,
        @JsonProperty("DocTotal") val DocTotal: BigDecimal? = null,
        @JsonProperty("U_venda_futura") val U_venda_futura: Int? = null,
    )

    companion object {
        /**
         * Release details only expose identities after both names have been checked as display names. v2 = the
         * check also rejects names that contain the login or a CPF/CNPJ; v1 details (weaker check) stay admin-only.
         */
        const val DETALHE_LIBERACAO_NOMES_SEGUROS = "[portal-display-names-v2] "
        const val DETALHE_LIBERACAO_NOMES_V1 = "[portal-display-names-v1] "
        private val leitor = JacksonMappers.kotlin()
        val SISTEMA = IdentidadePortal(nome = "Sistema", usuario = "sistema")
        private val HORA = DateTimeFormatter.ofPattern("HH:mm:ss")

        /**
         * Code de @AR_CF_EVENTO (ate 50). Com documento (ou chave) e fixo, para a nova tentativa da mesma operacao
         * cair no -2035 e nao duplicar; o contrato entra no fim e nunca e cortado: o mesmo adiantamento vinculado
         * depois a outro contrato e outra operacao (os servicos de vinculo e devolucao identificam a operacao por
         * contrato + documento). Sem documento nem chave, e unico.
         */
        internal fun codigo(tipo: TipoEventoContrato, documento: DocumentoEvento?, chave: String?, contrato: Int): String {
            val fixo = chave ?: documento?.docEntry?.let { "${tipo.name}-${documento.tipo}-$it" }
                ?: return UUID.randomUUID().toString().replace("-", "").take(50)
            val sufixo = "-C$contrato"
            if (fixo.length + sufixo.length <= 50) return fixo + sufixo
            // Hash the whole key, including the contract; truncating its right edge loses DocEntry digits.
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("${tipo.name}|${documento?.tipo}|${documento?.docEntry}|$fixo|$contrato".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return "H" + digest.take(49 - sufixo.length) + sufixo
        }

        /**
         * Code da linha TROCA: igual na nova tentativa da mesma troca, diferente entre duas trocas de verdade.
         * Entram o contrato, a assinatura da previa confirmada (linhas depois da troca, frete, adiantamentos
         * devolvidos e emitidos), os valores monetarios da previa e dos documentos criados, os documentos que o SAP
         * criou no batch (DocEntry novo a cada troca) e os nonces das liberacoes usadas (unicos). Limite: duas trocas com o mesmo plano a partir do mesmo estado do
         * contrato e sem documento nem liberacao (contrato sem adiantamento: +10, -10, +10) dao o mesmo Code; a
         * terceira fica so no log como repetida. Fechar isso pede uma chave de operacao vinda da tela.
         */
        internal fun chaveTroca(contrato: Int, assinatura: String, devolvidos: List<Int>, gerados: List<String>,
                                liberacoes: List<String>, valoresMonetarios: List<BigDecimal> = emptyList()): String {
            val partes = listOf("contrato=$contrato", "assinatura=$assinatura", "devolvidos=${devolvidos.sorted()}",
                "gerados=${gerados.sorted()}", "liberacoes=${liberacoes.sorted()}",
                "valores=${valoresMonetarios.map { it.stripTrailingZeros().toPlainString() }}")
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(partes.joinToString("\n").toByteArray())
            return "TROCA-" + hash.joinToString("") { "%02x".format(it) }.take(32)
        }

        /** "Sai: A 10; entra: B 10" (codigo e quantidade de cada item do pedido de troca). */
        internal fun detalheTroca(pedido: PedidoTroca): String {
            fun qtd(v: Any?): String = runCatching { BigDecimal(v.toString().trim().replace(',', '.')).stripTrailingZeros().toPlainString() }
                .getOrDefault(v.toString())
            val sai = pedido.itemSaida.joinToString(", ") { "${it.itemCode} ${qtd(it.quantidade)}" }
            val entra = pedido.itemRecebido.joinToString(", ") { "${it.ItemCode} ${qtd(it.Quantity)}" }
            return listOfNotNull(sai.ifEmpty { null }?.let { "Sai: $it" }, entra.ifEmpty { null }?.let { "entra: $it" })
                .joinToString("; ")
        }

        /** O SAP recusa Code repetido com -2035 ("This entry already exists..."). */
        internal fun repetido(mensagem: String?): Boolean =
            mensagem != null && (mensagem.contains("-2035") || mensagem.contains("already exists", ignoreCase = true))
    }
}
