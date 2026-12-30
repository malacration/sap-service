package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import org.slf4j.LoggerFactory
import org.springframework.security.core.context.SecurityContextHolder
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.module.kotlin.KotlinModule
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

/** Entidade do Service Layer que recebe os campos U_portal_*. */
enum class TipoCarimbo { DOCUMENTO, CONTRATO }

/**
 * Grava nos documentos do portal quem criou e quem alterou por ultimo (U_portal_*). O UserSign do SAP e
 * sempre o usuario do Service Layer, entao sem isso nao da para saber a pessoa.
 *
 * Um ponto so: [br.andrew.sap.services.abstracts.EntitiesService] e o BatchService passam por aqui todo
 * corpo de POST/PATCH/PUT dos servicos que declaram `carimbo`. Regras:
 *  - criacao grava criado_* e alterado_*; alteracao grava so alterado_*;
 *  - sem usuario logado (schedules) nada e carimbado;
 *  - U_portal_* vindos do cliente nunca chegam ao SAP (ver [carimbar]);
 *  - os campos entram so no JSON que vai para o SAP, nao no model Document: o mesmo model responde ao
 *    navegador (o usuario do SSO e o CPF) e recebe JSON dele (daria para forjar o valor);
 *  - desligado por tipo ate o [AtivacaoCarimboPortal] confirmar que o SAP conhece os campos: com um campo
 *    desconhecido o Service Layer recusa o documento inteiro.
 *
 * Objeto, e nao bean, porque os ~80 servicos que herdam de EntitiesService tem construtor proprio.
 */
object CarimboPortal {
    const val CRIADO_POR = "U_portal_criado_por"
    const val CRIADO_SAP = "U_portal_criado_sap"
    const val CRIADO_EMAIL = "U_portal_criado_email"
    const val CRIADO_EM = "U_portal_criado_em"
    const val ALTERADO_POR = "U_portal_alterado_por"
    const val ALTERADO_SAP = "U_portal_alterado_sap"
    const val ALTERADO_EMAIL = "U_portal_alterado_email"
    const val ALTERADO_EM = "U_portal_alterado_em"
    val CAMPOS_ALTERADO = listOf(ALTERADO_POR, ALTERADO_SAP, ALTERADO_EMAIL, ALTERADO_EM)
    val CAMPOS = listOf(CRIADO_POR, CRIADO_SAP, CRIADO_EMAIL, CRIADO_EM) + CAMPOS_ALTERADO

    private val logger = LoggerFactory.getLogger(CarimboPortal::class.java)
    // sem o ajuste a arvore troca BigDecimal 100.00 por 1E+2 e o corpo deixa de ser igual ao do model
    private val mapper = JacksonMappers.jackson2Builder().addModule(KotlinModule.Builder().build())
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build()
    private val FORMATO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
    private val ativos: MutableSet<TipoCarimbo> = ConcurrentHashMap.newKeySet()
    private val autor = ThreadLocal<IdentidadePortal>()

    @Volatile internal var resolver: (User) -> IdentidadePortal = IdentidadePortal::doLogin
    @Volatile internal var zona: ZoneId = ZoneId.of("America/Porto_Velho")
    @Volatile internal var clock: Clock = Clock.systemUTC()

    fun ativar(tipo: TipoCarimbo) { ativos += tipo }
    fun desativar(tipo: TipoCarimbo) { ativos -= tipo }
    fun ativo(tipo: TipoCarimbo) = tipo in ativos

    /** Data de hoje da venda futura (venda-futura.zona-negocio): o servidor roda em UTC, onde depois das 20h ja e amanha. */
    fun hoje(): LocalDate = agora().toLocalDate()

    fun agora(): LocalDateTime = LocalDateTime.now(clock.withZone(zona)).truncatedTo(ChronoUnit.SECONDS)

    /** Usuario logado na thread atual; nulo em schedule ou rota publica. Nunca lanca. */
    fun atual(): IdentidadePortal? = try {
        (SecurityContextHolder.getContext().authentication as? User)?.let { resolver(it) }
    } catch (e: Exception) {
        logger.warn("Rastreio: usuario logado nao identificado: {}", e.message)
        null
    }

    /**
     * O que for criado em [bloco] sai em nome de [criador], e nao do usuario logado: venda aprovada (o
     * autor e quem pediu) e contrato criado pelo schedule (o autor e quem criou o pedido).
     */
    fun <T> comCriador(criador: IdentidadePortal?, bloco: () -> T): T {
        if (criador == null) return bloco()
        val anterior = autor.get()
        autor.set(criador)
        try {
            return bloco()
        } finally {
            if (anterior == null) autor.remove() else autor.set(anterior)
        }
    }

    /**
     * Corpo a enviar ao SAP. Os U_portal_* que vierem no corpo sao do cliente (Map, texto JSON ou model que
     * leu o JSON dele) e saem sempre, mesmo com o carimbo desligado ou sem usuario; o servidor poe os dele
     * depois. Unica excecao: o PUT ([substituicao]) de um model tipado, que o servidor leu do SAP para
     * regravar inteiro (a troca grava o contrato assim, e o PUT zera o campo omitido): os criado_* dele sao
     * do SAP e ficam; os alterado_* ficam so se nao houver carimbo novo. Nenhum controller recebe Contrato
     * do navegador (CarimboPortalTest confere). Quando o PUT tipado sai sem os campos (carimbo desligado),
     * [auditoriaOmitida] diz o que restaurar depois do sucesso.
     *
     * Sem nada a tirar nem a por, devolve o proprio corpo. Falha ao ler o corpo devolve o original: o
     * rastreio nao derruba a gravacao.
     */
    fun carimbar(tipo: TipoCarimbo?, corpo: Any, criacao: Boolean, substituicao: Boolean = false): Any {
        if (tipo == null) return corpo
        return try {
            val texto = corpo is String
            val json = arvore(corpo) ?: return corpo
            val doServidor = substituicao && !texto && corpo !is Map<*, *> && corpo !is JsonNode
            val campos = if (ativo(tipo)) campos(criacao) else emptyMap()
            val remover = when {
                !ativo(tipo) -> CAMPOS
                !doServidor -> CAMPOS
                campos.isEmpty() -> emptyList()
                else -> CAMPOS_ALTERADO
            }
            val tirou = remover.filter { json.has(it) }.onEach { json.remove(it) }
            if (tirou.isEmpty() && campos.isEmpty()) return corpo
            campos.forEach { (campo, valor) -> if (valor == null) json.putNull(campo) else json.put(campo, valor) }
            if (texto) mapper.writeValueAsString(json) else json
        } catch (e: Exception) {
            logger.error("Rastreio: documento enviado ao SAP sem o usuario do portal", e)
            corpo
        }
    }

    /** O corpo sem nenhum U_portal_*: a nova tentativa depois de o SAP recusar os campos do rastreio. */
    fun semCampos(tipo: TipoCarimbo?, corpo: Any): Any {
        if (tipo == null) return corpo
        return try {
            val json = arvore(corpo) ?: return corpo
            if (CAMPOS.none { json.has(it) }) return corpo
            CAMPOS.forEach { json.remove(it) }
            if (corpo is String) mapper.writeValueAsString(json) else json
        } catch (e: Exception) {
            logger.error("Rastreio: campos do portal nao retirados do corpo", e)
            corpo
        }
    }

    /**
     * Os U_portal_* guardados num model tipado ([corpo], lido do SAP) que nao foram no corpo [enviado] de um
     * PUT. O PUT zera o campo omitido: depois do sucesso quem gravou chama a [RestauracaoAuditoriaPortal] com
     * estes valores. Vale para todo PUT que omitiu: carimbo desligado (kill switch ou desligado por um no velho)
     * e nova tentativa sem os campos. Corpo do cliente (texto, Map, JsonNode) nao conta: o valor dele nunca e
     * confiavel. Nunca lanca; na duvida devolve vazio.
     */
    fun auditoriaOmitida(tipo: TipoCarimbo?, corpo: Any, enviado: Any): Map<String, Any?> {
        if (tipo == null || corpo is String || corpo is Map<*, *> || corpo is JsonNode) return emptyMap()
        return try {
            val guardado = arvore(corpo) ?: return emptyMap()
            val foi = if (enviado === corpo) guardado else arvore(enviado) ?: return emptyMap()
            CAMPOS.filter { guardado.has(it) && !guardado.get(it).isNull && !foi.has(it) }
                .associateWith { guardado.get(it).asString() }
        } catch (e: Exception) {
            logger.error("Rastreio: campos do portal omitidos no PUT nao identificados", e)
            emptyMap()
        }
    }

    /** Copia editavel do corpo como objeto JSON; nulo se o corpo nao for um objeto. */
    private fun arvore(corpo: Any): ObjectNode? = when (corpo) {
        is String -> mapper.readTree(corpo)
        is JsonNode -> corpo.deepCopy()
        else -> mapper.valueToTree(corpo)
    } as? ObjectNode

    /**
     * Guarda quem pediu num documento retido para aprovacao (U_payload de @AUTORIZACAO), com as mesmas chaves
     * U_portal_criado_*: na aprovacao o documento sai em nome dele ([comCriador]) e nao do aprovador. Insere no
     * comeco do texto para nao reescrever o resto do JSON (numeros e datas seguem como estavam). Grava mesmo com
     * o carimbo desligado: a aprovacao pode acontecer depois de ele ligar. Falha devolve o JSON original.
     */
    fun guardarCriador(json: String, criador: IdentidadePortal?): String {
        if (criador == null) return json
        return try {
            val corpo = json.trimStart()
            if (!corpo.startsWith("{")) return json
            val campos = mapper.writeValueAsString(linkedMapOf(
                CRIADO_POR to criador.usuario.take(100),
                CRIADO_SAP to criador.codigoSap,
                CRIADO_EMAIL to criador.email,
            ).filterValues { it != null }).trim().removePrefix("{").removeSuffix("}")
            val resto = corpo.removePrefix("{").trimStart()
            if (resto.startsWith("}")) "{$campos$resto" else "{$campos,$resto"
        } catch (e: Exception) {
            logger.error("Rastreio: documento retido sem o usuario do portal", e)
            json
        }
    }

    /**
     * O SAP recusou uma gravacao por causa dos proprios campos do rastreio (ex.: um no do Service Layer com
     * metadado velho)? Se sim, desliga e responde true: quem gravou manda de novo sem os campos
     * ([semCampos]), e o [AtivacaoCarimboPortal] religa depois. A recusa (4xx) prova que nada foi gravado.
     */
    fun conferirRecusa(mensagem: String?): Boolean {
        if (mensagem == null || !mensagem.contains("U_portal_")) return false
        if (ativos.isNotEmpty()) {
            ativos.clear()
            logger.error("Rastreio do usuario do portal desligado: o SAP recusou os campos U_portal_*: {}", mensagem)
        }
        return true
    }

    private fun campos(criacao: Boolean): Map<String, String?> {
        val logado = atual()
        val criador = if (criacao) autor.get() ?: logado else null
        val alterador = logado ?: criador ?: return emptyMap()
        val campos = linkedMapOf<String, String?>()
        val momento = agora().format(FORMATO)
        if (criador != null) {
            campos[CRIADO_POR] = criador.usuario.take(100)
            campos[CRIADO_SAP] = criador.codigoSap
            campos[CRIADO_EMAIL] = criador.email
            campos[CRIADO_EM] = momento
        }
        // nulo de proposito na alteracao: sem isso o e-mail de quem alterou antes ficaria com o novo usuario
        campos[ALTERADO_POR] = alterador.usuario.take(100)
        campos[ALTERADO_SAP] = alterador.codigoSap
        campos[ALTERADO_EMAIL] = alterador.email
        campos[ALTERADO_EM] = momento
        return if (criacao) campos.filterValues { it != null } else campos
    }
}
