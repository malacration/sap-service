package br.andrew.sap.infrastructure.configurations.softexpert

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.LoggerContextListener
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.ContextAwareBase
import ch.qos.logback.core.spi.FilterReply
import org.apache.axis.transport.http.HTTPSender
import org.apache.commons.logging.Log
import org.slf4j.ILoggerFactory
import org.slf4j.LoggerFactory
import org.slf4j.Marker
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Impede que o Axis 1.4 registre requisicoes em DEBUG/TRACE.
 *
 * O `HTTPSender` do Axis loga em DEBUG (via commons-logging -> SLF4J -> logback) os headers HTTP
 * de saida, inclusive `Authorization` (API key do SE ou `Basic user:senha`). Um `logging.level`
 * de DEBUG ou uma troca de nivel pelo actuator `/loggers` vazaria a credencial.
 *
 * Defesa em camadas:
 * 1. Independente do backend de log (obrigatoria): o campo estatico `log` do `HTTPSender` (e do
 *    `CommonsHTTPSender`, se carregavel) e trocado por [NoDebugLog], que descarta sempre
 *    DEBUG/TRACE e delega o resto. Nenhuma troca de nivel, backend ou reset do log reabilita esse
 *    DEBUG. Se nao for possivel instalar (campo ausente/final numa versao diferente do Axis),
 *    [install] falha e a aplicacao nao sobe.
 * 2. Logback (backend padrao do Spring Boot), quando presente: [AxisDebugDenyFilter] nega
 *    DEBUG/TRACE de todo `org.apache.axis.*` antes da checagem de nivel; [ResetListener]
 *    (reset-resistant) recoloca o filtro se o logback for reconfigurado; o nivel de
 *    `org.apache.axis` e elevado para INFO se estiver abaixo disso.
 */
object AxisLogGuard {

    const val AXIS_LOGGER = "org.apache.axis"

    /** Classes do Axis que registram a requisicao HTTP de saida (com `Authorization`) em DEBUG. */
    val SENDERS = listOf(
        "org.apache.axis.transport.http.HTTPSender",
        "org.apache.axis.transport.http.CommonsHTTPSender",
    )

    @Synchronized
    fun install(loggerFactory: ILoggerFactory = LoggerFactory.getILoggerFactory()) {
        installSenderLogs()
        check(isSenderGuardInstalled()) {
            "Nao foi possivel proteger o log do ${HTTPSender::class.java.name}: o Axis registraria o " +
                "header Authorization do SoftExpert em DEBUG."
        }
        val context = loggerFactory as? LoggerContext
        if (context != null) {
            if (context.turboFilterList.none { it is AxisDebugDenyFilter })
                context.addTurboFilter(AxisDebugDenyFilter().also { it.context = context; it.start() })
            if (context.copyOfListenerList.none { it is ResetListener })
                context.addListener(ResetListener().also { it.context = context })
            val axis = context.getLogger(AXIS_LOGGER)
            if (!axis.effectiveLevel.isGreaterOrEqual(Level.INFO))
                axis.level = Level.INFO
        }
    }

    private fun installSenderLogs() {
        SENDERS.forEach { className ->
            val field = try {
                senderLogField(className)
            } catch (e: ClassNotFoundException) {
                return@forEach // classe ausente: nada a proteger
            } catch (e: LinkageError) {
                return@forEach // CommonsHTTPSender sem commons-httpclient: nao e utilizavel
            }
            val current = field.get(null) as Log
            if (current !is NoDebugLog) field.set(null, NoDebugLog(current))
        }
    }

    private fun senderLogField(className: String): Field =
        Class.forName(className).getDeclaredField("log").also {
            check(Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers)) {
                "campo log inesperado em $className"
            }
            it.isAccessible = true
        }

    /** Verdadeiro se o envio HTTP padrao do Axis (`HTTPSender`) esta protegido. */
    fun isSenderGuardInstalled(): Boolean =
        senderLogField(HTTPSender::class.java.name).get(null) is NoDebugLog

    /** Somente testes: remove a protecao para provar que o vazamento existe sem ela. */
    internal fun uninstallForTests(logback: Boolean = true, senders: Boolean = true) {
        if (senders) {
            SENDERS.forEach { className ->
                val field = try { senderLogField(className) } catch (e: ClassNotFoundException) { return@forEach }
                    catch (e: LinkageError) { return@forEach }
                (field.get(null) as? NoDebugLog)?.let { field.set(null, it.delegate) }
            }
        }
        if (logback) {
            val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
            context.turboFilterList.removeIf { it is AxisDebugDenyFilter }
            context.copyOfListenerList.filterIsInstance<ResetListener>().forEach { context.removeListener(it) }
        }
    }

    /** Delega INFO/WARN/ERROR/FATAL e descarta sempre DEBUG/TRACE. */
    internal class NoDebugLog(val delegate: Log) : Log {
        override fun isDebugEnabled() = false
        override fun isTraceEnabled() = false
        override fun debug(message: Any?) {}
        override fun debug(message: Any?, t: Throwable?) {}
        override fun trace(message: Any?) {}
        override fun trace(message: Any?, t: Throwable?) {}
        override fun isInfoEnabled() = delegate.isInfoEnabled
        override fun isWarnEnabled() = delegate.isWarnEnabled
        override fun isErrorEnabled() = delegate.isErrorEnabled
        override fun isFatalEnabled() = delegate.isFatalEnabled
        override fun info(message: Any?) = delegate.info(message)
        override fun info(message: Any?, t: Throwable?) = delegate.info(message, t)
        override fun warn(message: Any?) = delegate.warn(message)
        override fun warn(message: Any?, t: Throwable?) = delegate.warn(message, t)
        override fun error(message: Any?) = delegate.error(message)
        override fun error(message: Any?, t: Throwable?) = delegate.error(message, t)
        override fun fatal(message: Any?) = delegate.fatal(message)
        override fun fatal(message: Any?, t: Throwable?) = delegate.fatal(message, t)
    }

    internal fun isAxisLogger(name: String?): Boolean =
        name != null && (name == AXIS_LOGGER || name.startsWith("$AXIS_LOGGER."))

    class AxisDebugDenyFilter : TurboFilter() {
        override fun decide(
            marker: Marker?, logger: Logger?, level: Level?, format: String?,
            params: Array<out Any>?, t: Throwable?
        ): FilterReply =
            if (level != null && !level.isGreaterOrEqual(Level.INFO) && isAxisLogger(logger?.name))
                FilterReply.DENY
            else
                FilterReply.NEUTRAL
    }

    class ResetListener : ContextAwareBase(), LoggerContextListener {
        override fun isResetResistant() = true
        override fun onStart(context: LoggerContext) {}
        override fun onStop(context: LoggerContext) {}
        override fun onLevelChange(logger: Logger, level: Level?) {}
        // O reset do logback limpa os TurboFilters antes de notificar os listeners.
        override fun onReset(context: LoggerContext) {
            if (context.turboFilterList.none { it is AxisDebugDenyFilter })
                context.addTurboFilter(AxisDebugDenyFilter().also { it.context = context; it.start() })
        }
    }
}
