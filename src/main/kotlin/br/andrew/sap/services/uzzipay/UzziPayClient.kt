package br.andrew.sap.services.uzzipay

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.json.asTextJackson2
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import org.slf4j.LoggerFactory
import org.slf4j.Marker
import org.springframework.http.HttpStatusCode
import org.springframework.http.RequestEntity
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.RestTemplate
import tools.jackson.databind.JsonNode

/**
 * Toda chamada à UzziPay passa por aqui: o endereço, o token e o corpo da resposta não saem para o log nem para quem trata o erro.
 * De uma falha sobram o status HTTP (ou o tipo do erro), a [UzziPayProviderCause] conhecida e, só no log, os campos recusados.
 */
internal object UzziPayClient {
    private val logger = LoggerFactory.getLogger(UzziPayClient::class.java)
    private val mapper = JacksonMappers.plain()

    /** Nome de campo ou código, como payer.addresses[0].zipCode ou E001. Frase, só dígitos, e-mail, URL e JWT não passam. */
    private val identifier = Regex("""(?=.{1,40}$)[A-Za-z][A-Za-z_]*\d{0,3}(\[\d{1,2}])?(\.[A-Za-z][A-Za-z_]*\d{0,3}(\[\d{1,2}])?)*""")

    fun <T : Any> exchange(
        restTemplate: RestTemplate,
        responseType: Class<T>,
        request: () -> RequestEntity<*>,
    ): T? {
        val result = UzziPayLogFilter.withoutDiagnostics { runCatching { restTemplate.exchange(request(), responseType).body } }
        val failure = result.exceptionOrNull() ?: return result.getOrNull()
        if (failure is Error) throw failure
        val http = failure as? RestClientResponseException
        val errors = http?.takeIf { it.statusCode.is4xxClientError }?.let { errorsOf(it.responseBodyAsByteArray) }.orEmpty()
        logger.warn("Falha na chamada à UzziPay ({}): {}{}", responseType.simpleName,
            http?.let { "HTTP ${it.statusCode.value()}" } ?: generateSequence(failure) { it.cause }.last().javaClass.simpleName,
            rejectedFields(errors))
        throw UzziPayHttpException(http?.statusCode, classify(errors))
    }

    private fun errorsOf(body: ByteArray): List<JsonNode> = try {
        mapper.readTree(body)?.path("errors")?.takeIf { it.isArray }?.toList().orEmpty()
    } catch (_: RuntimeException) {
        emptyList()
    }

    /** Nunca description nem message: são texto livre e podem repetir dados do cliente. */
    private fun rejectedFields(errors: List<JsonNode>): String {
        val fields = errors.take(10).mapNotNull { error ->
            listOf("field", "code")
                .mapNotNull { name -> error.path(name).asTextJackson2().takeIf(identifier::matches)?.let { "$name=$it" } }
                .joinToString(" ").ifEmpty { null }
        }
        return if (fields.isEmpty()) "" else fields.joinToString("; ", prefix = ". Recusado: ")
    }

    private fun classify(errors: List<JsonNode>): UzziPayProviderCause? {
        if (errors.any {
                it.path("field").asTextJackson2().equals("email", ignoreCase = true) ||
                    it.path("code").asTextJackson2().equals("Email", ignoreCase = true) ||
                    it.path("description").asTextJackson2().contains("'Email'", ignoreCase = true)
            }) return UzziPayProviderCause.INVALID_EMAIL
        if (errors.any {
                it.path("field").asTextJackson2().equals("amount", ignoreCase = true) &&
                    it.path("description").asTextJackson2().equals("Amount must be greater than zero.", ignoreCase = true)
            }) return UzziPayProviderCause.NON_POSITIVE_AMOUNT
        return null
    }
}

internal enum class UzziPayProviderCause(val displayMessage: String) {
    INVALID_EMAIL("E-mail do cliente invalido para gerar Pix na Uzzipay."),
    NON_POSITIVE_AMOUNT("Dados invalidos: Amount must be greater than zero."),
}

internal class UzziPayHttpException(
    val status: HttpStatusCode? = null,
    val providerCause: UzziPayProviderCause? = null,
) : RuntimeException("Falha de comunicação com a uzzipay")

/**
 * O RestTemplate e o Apache clássico registram na thread da chamada, inclusive os logs de wire.
 * A filtragem acontece antes de criar o evento de log e vale só durante a troca com a UzziPay.
 */
private object UzziPayLogFilter : TurboFilter() {
    private val muted = ThreadLocal<Boolean>()

    fun <T> withoutDiagnostics(action: () -> T): T {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        if (this !in context.turboFilterList) synchronized(this) {
            if (this !in context.turboFilterList) context.addTurboFilter(this)
        }
        val previous = muted.get()
        muted.set(true)
        try {
            return action()
        } finally {
            if (previous == null) muted.remove() else muted.set(previous)
        }
    }

    override fun decide(
        marker: Marker?, logger: Logger, level: Level, format: String?, params: Array<out Any?>?, throwable: Throwable?,
    ): FilterReply = if (muted.get() == true) FilterReply.DENY else FilterReply.NEUTRAL
}
