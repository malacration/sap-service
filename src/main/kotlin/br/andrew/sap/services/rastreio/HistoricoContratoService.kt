package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.sha256Hex
import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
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
import br.andrew.sap.infrastructure.json.asTextJackson2
import br.andrew.sap.model.exceptions.SapGenericException
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import br.andrew.sap.services.security.AuthService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.time.format.DateTimeFormatter
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * @AR_CF_EVENTO no Service Layer (UDO master data criado em RastreioContratoConfiguration).
 *
 * Cliente HTTP proprio, com prazo: o ContratosEmCorrecao grava aqui segurando a vez das rotinas, e o cliente comum espera a
 * resposta para sempre. Prazo estourado = nao se sabe se gravou; quem chama rele o historico ou tenta de novo (Code fixo).
 */
@Service
class EventoContratoService internal constructor(env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService) :
    EntitiesService<EventoContrato>(env, restTemplate, authService) {
    @Autowired
    constructor(env: SapEnvrioment, config: RestTemplateConfig, authService: AuthService) :
        this(env, config.diagnosticoRestTemplate(Duration.ofSeconds(5), Duration.ofSeconds(15)), authService)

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
 *
 * naHora = grava na thread de quem chama, para ele poder conferir o historico em seguida; tambem nao lanca.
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
        naHora: Boolean = false,
    ) {
        try {
            if (contrato == null || contrato <= 0) return
            val evento = montar(contrato, tipo, documento, valor, detalhe, freteAntes, freteDepois,
                autor ?: CarimboPortal.atual() ?: SISTEMA, chave)
            if (naHora) gravar(evento) else executor.execute { gravar(evento) }
        } catch (e: Exception) {
            logger.warn("Historico do contrato {}: evento {} nao registrado ({})", contrato, tipo, e.javaClass.simpleName)
        }
    }

    /**
     * NOTA_EMITIDA para cada nota de contrato (U_venda_futura) criada num $batch ja confirmado. Le o corpo
     * que o SAP devolveu do POST; o que nao for nota de contrato e ignorado.
     */
    fun registrarNotasEmitidas(respostas: List<BatchResponse>, detalhe: String?) {
        try {
            documentosGerados(respostas)
                .filter { it.DocObjectCode == "oInvoices" && (it.U_venda_futura ?: 0) > 0 }
                .forEach {
                    registrar(it.U_venda_futura, TipoEventoContrato.NOTA_EMITIDA, DocumentoEvento("OINV", it.DocEntry, it.DocNum),
                        valor = it.DocTotal, detalhe = detalhe)
                }
        } catch (e: Exception) {
            logger.warn("Historico do contrato: notas emitidas nao registradas ({})", e.javaClass.simpleName)
        }
    }

    /**
     * Troca de produtos ja gravada (o $batch voltou sem erro): TROCA com a diferenca e o frete antes/depois,
     * ADIANTAMENTO_DEVOLVIDO para cada adiantamento que a previa confirmada devolvia e SALDO_EMITIDO para
     * cada adiantamento que o SAP criou no batch. [linhasRepetidas]: ver [detalheTroca].
     */
    fun registrarTroca(previa: PreviaTroca, pedido: PedidoTroca, respostas: List<BatchResponse>?,
                       linhasRepetidas: Map<Pair<String, Int?>, Int>) {
        try {
            val contrato = previa.contrato
            val gerados = documentosGerados(respostas)
            val chave = chaveTroca(contrato, previa.assinatura, previa.boletosCancelar.mapNotNull { it.docEntry },
                gerados.map { "${it.DocObjectCode}:${it.DocEntry}" }, pedido.liberacoes.orEmpty(),
                listOf(previa.produtosAtual, previa.produtosNovo, previa.diferencaProdutos, previa.freteAtual,
                    previa.freteNovo, previa.diferencaFrete, previa.diferencaTotal) +
                    previa.boletosCancelar.map { it.valor } + previa.boletosEmitir.map { it.valor } + gerados.mapNotNull { it.DocTotal })
            registrar(contrato, TipoEventoContrato.TROCA, valor = previa.diferencaTotal, detalhe = detalheTroca(pedido, linhasRepetidas),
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
            logger.warn("Historico do contrato {}: troca nao registrada ({})", previa.contrato, e.javaClass.simpleName)
        }
    }

    fun listar(contrato: Int): List<EventoContrato> =
        eventos.getAll(EventoContrato::class.java, Filter(Predicate("U_Contrato", contrato, Condicao.EQUAL)))
            .filter { it.U_Tipo != PLANO_EQUALIZACAO }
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
        } catch (e: Exception) {
            val sap = (e as? SapGenericException)?.erro
            val http = (e as? RestClientResponseException) ?: e.cause as? RestClientResponseException
            val corpo = http?.responseBodyAsString
            val codigo = sap?.error?.code?.trim()?.toIntOrNull() ?: corpo?.let(::codigoSapDoCorpo)
            if (codigo == -2035 || repetido(e.message) || repetido(corpo)) {
                logger.info("Historico do contrato {}: evento {} ja registrado", evento.U_Contrato, evento.Code)
            } else {
                val status = sap?.httpStatusCode ?: http?.statusCode
                val falha = status?.let { "HTTP ${it.value()}" } ?: e.javaClass.simpleName
                logger.warn("Historico do contrato {}: evento {} nao gravado ({}, código SAP {})",
                    evento.U_Contrato, evento.Code, falha, codigo ?: "indisponível")
            }
        }
    }

    /** Extrai só o código numérico. Mensagem, corpo e exceção podem incluir dados do cliente. */
    private fun codigoSapDoCorpo(corpo: String): Int? = runCatching {
        leitor.readTree(corpo).path("error").path("code").asTextJackson2().trim().toIntOrNull()
    }.getOrNull()

    @JsonIgnoreProperties(ignoreUnknown = true)
    internal class NotaGerada(
        @JsonProperty("DocObjectCode") val DocObjectCode: String? = null,
        @JsonProperty("DocEntry") val DocEntry: Int? = null,
        @JsonProperty("DocNum") val DocNum: Int? = null,
        @JsonProperty("DocTotal") val DocTotal: BigDecimal? = null,
        @JsonProperty("U_venda_futura") val U_venda_futura: Int? = null,
    )

    companion object {
        /** Documentos que o SAP criou no lote. Resposta que nao da para ler fica de fora: o lote ja foi gravado. */
        internal fun documentosGerados(respostas: List<BatchResponse>?): List<NotaGerada> =
            respostas.orEmpty().asSequence()
                // Um PUT/PATCH pode devolver o documento existente, inclusive um ODPI que a troca desvinculou.
                .filter { it.statusCode == 201 }
                .mapNotNull { it.lerJson(leitor, NotaGerada::class.java) }
                .filter { (it.DocEntry ?: 0) > 0 && !it.DocObjectCode.isNullOrBlank() }
                .distinctBy { it.DocObjectCode to it.DocEntry }
                .toList()

        /**
         * Release details only expose identities after both names have been checked as display names (never the
         * login or a CPF/CNPJ). Details without the marker stay admin-only.
         */
        const val DETALHE_LIBERACAO_NOMES_SEGUROS = "[portal-display-names-v2] "
        /** Linha de controle da equalizacao (PlanosEqualizacaoService): fica na mesma tabela, mas nao e acao do historico. */
        const val PLANO_EQUALIZACAO = "EQUALIZACAO_PLANO"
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
            val digest = sha256Hex("${tipo.name}|${documento?.tipo}|${documento?.docEntry}|$fixo|$contrato")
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
            return "TROCA-" + sha256Hex(partes.joinToString("\n")).take(32)
        }

        /**
         * "Sai: A 10; entra: B 10" (codigo e quantidade de cada item do pedido de troca). [linhasRepetidas] tem a posicao, por
         * item e LineId, do item que estava em mais de uma linha do contrato: "Sai: A 9 (linha 1), A 2 (linha 2)".
         */
        internal fun detalheTroca(pedido: PedidoTroca, linhasRepetidas: Map<Pair<String, Int?>, Int> = emptyMap()): String {
            fun qtd(v: Any?): String = runCatching { BigDecimal(v.toString().trim().replace(',', '.')).stripTrailingZeros().toPlainString() }
                .getOrDefault(v.toString())
            val sai = pedido.itemSaida.joinToString(", ") {
                "${it.itemCode} ${qtd(it.quantidade)}" + (linhasRepetidas[it.itemCode to it.LineId]?.let { n -> " (linha $n)" } ?: "")
            }
            val entra = pedido.itemRecebido.joinToString(", ") { "${it.ItemCode} ${qtd(it.Quantity)}" }
            return listOfNotNull(sai.ifEmpty { null }?.let { "Sai: $it" }, entra.ifEmpty { null }?.let { "entra: $it" })
                .joinToString("; ")
        }

        /** O SAP recusa Code repetido com -2035 ("This entry already exists..."). */
        internal fun repetido(mensagem: String?): Boolean =
            mensagem != null && (mensagem.contains("-2035") || mensagem.contains("already exists", ignoreCase = true))
    }
}
