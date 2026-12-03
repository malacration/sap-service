package br.andrew.sap.infrastructure.configurations.softexpert

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.LoggerContextListener
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.ContextAwareBase
import ch.qos.logback.core.spi.FilterReply
import org.apache.axis.transport.http.HTTPSender
import org.slf4j.LoggerFactory
import org.slf4j.Marker

/**
 * Impede que o Axis 1.4 registre requisicoes em DEBUG/TRACE.
 *
 * O `HTTPSender` do Axis loga em DEBUG (via commons-logging -> SLF4J -> logback) os headers HTTP
 * de saida, inclusive `Authorization` (API key do SE ou `Basic user:senha`). Um `logging.level`
 * de DEBUG ou uma troca de nivel pelo actuator `/loggers` vazaria a credencial.
 *
 * Defesa em camadas:
 * - [AxisDebugDenyFilter]: TurboFilter do logback que nega DEBUG/TRACE de `org.apache.axis.*`
 *   antes da checagem de nivel, entao trocar o nivel (global ou do pacote) nao reabilita o log;
 * - [ResetListener] (reset-resistant) recoloca o filtro se o logback for reconfigurado;
 * - o nivel de `org.apache.axis` e elevado para INFO se estiver abaixo disso;
 * - [install] falha se, ao final, o logger do `HTTPSender` ainda estiver com DEBUG habilitado
 *   (ex.: backend de log diferente do logback), em vez de subir vazando credenciais.
 */
object AxisLogGuard {

    const val AXIS_LOGGER = "org.apache.axis"

    @Synchronized
    fun install() {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext
        if (context != null) {
            if (context.turboFilterList.none { it is AxisDebugDenyFilter })
                context.addTurboFilter(AxisDebugDenyFilter().also { it.context = context; it.start() })
            if (context.copyOfListenerList.none { it is ResetListener })
                context.addListener(ResetListener().also { it.context = context })
            val axis = context.getLogger(AXIS_LOGGER)
            if (!axis.effectiveLevel.isGreaterOrEqual(Level.INFO))
                axis.level = Level.INFO
        }
        // Mesmo caminho que o HTTPSender usa para obter o logger.
        check(!org.apache.commons.logging.LogFactory.getLog(HTTPSender::class.java.name).isDebugEnabled) {
            "DEBUG habilitado para ${HTTPSender::class.java.name} e nao foi possivel bloquear: " +
                "o Axis registraria o header Authorization do SoftExpert. Ajuste o log para INFO."
        }
    }

    /** Somente testes: remove a protecao para provar que o vazamento existe sem ela. */
    internal fun uninstallForTests() {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
        context.turboFilterList.removeIf { it is AxisDebugDenyFilter }
        context.copyOfListenerList.filterIsInstance<ResetListener>().forEach { context.removeListener(it) }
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
