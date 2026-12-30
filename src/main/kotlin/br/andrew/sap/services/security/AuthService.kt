package br.andrew.sap.services.security
import br.andrew.sap.infrastructure.configurations.TemposServiceLayer
import br.andrew.sap.model.sistema.Login
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.services.abstracts.SessaoIndisponivelException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestTemplate
import java.net.URI
import java.util.Date
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Service
open class AuthService(
    private val env: SapEnvrioment,
    private val restTemplate: RestTemplate,
    private val tempos: TemposServiceLayer = TemposServiceLayer()
) {
    private val logger = LoggerFactory.getLogger(AuthService::class.java)
    private val lock = ReentrantLock()
    @Volatile
    private var session : Session? = null

    private class Falha(val em: Long, val erro: Exception)
    /** O ultimo login que falhou; so se le e grava com a trava. */
    private var falha: Falha? = null

    fun getToken(login : Login) : Session {
        return ensureSession(login)
    }

    fun keepAlive(login: Login = env.getLogin()): Session {
        return ensureSession(login)
    }

    fun refreshToken(login: Login = env.getLogin()): Session {
        return ensureSession(login, forceRefresh = true)
    }

    /**
     * Sessao atual se ainda estiver valida, sem login e sem tocar na trava: null quando falta, esta vencendo
     * ou vencida. Para trabalho de fundo (ex.: restauracao da auditoria do portal) que nao pode disputar a
     * trava com o negocio nem ficar preso num login lento.
     */
    fun sessaoValidaSemEspera(): Session? = session?.takeIf { !shouldRefresh(it) }

    fun invalidateSession(sessionId: String? = null) {
        lock.withLock {
            if (sessionId == null || session?.sessionId == sessionId) {
                session = null
            }
        }
    }

    fun <T> executeWithValidSession(login: Login = env.getLogin(), action: (Session) -> T): T {
        val current = ensureSession(login)
        return try {
            action(current)
        } catch (ex: HttpClientErrorException) {
            if (!isSessionInvalid(ex)) {
                throw ex
            }

            logger.warn("Sessao do Service Layer invalida, renovando login")
            invalidateSession(current.sessionId)
            val refreshed = refreshToken(login)
            action(refreshed)
        }
    }

    private fun ensureSession(login: Login, forceRefresh: Boolean = false): Session {
        val current = session
        if (!forceRefresh && current != null && !shouldRefresh(current)) {
            return current
        }

        val pedido = System.nanoTime()
        return lock.withLock {
            val espera = System.nanoTime() - pedido
            val lockedSession = session
            if (!forceRefresh && lockedSession != null && !shouldRefresh(lockedSession)) {
                tempos.sessao(espera, null)
                return lockedSession
            }

            // quem ja esperava recebe a mesma falha: com o SAP parado, cada um da fila tentaria o proprio login ate o limite
            // a renovacao comeca antes do vencimento: se falhar, a sessao atual ainda serve, e a proxima tentativa espera um pouco
            val aindaVale = lockedSession?.takeIf { !forceRefresh && !it.isExpire() }
            falha?.takeIf { it.em - pedido > 0 || (aindaVale != null && System.nanoTime() - it.em < PAUSA_RENOVACAO) }?.let {
                tempos.sessao(espera, null)
                return aindaVale ?: throw it.erro
            }

            val inicio = System.nanoTime()
            val renewedSession = try { login(login) } catch (e: Exception) {
                falha = Falha(System.nanoTime(), e)
                if (aindaVale == null) throw e
                logger.warn("Renovacao da sessao do Service Layer falhou; segue a atual, que ainda vale", e)
                return aindaVale
            } finally { tempos.sessao(espera, System.nanoTime() - inicio) }
            session = renewedSession
            falha = null
            renewedSession
        }
    }

    private fun login(login: Login): Session {
        val url = URI("${env.host}/b1s/v1/Login")
        val response = try { restTemplate.postForEntity(url, login, Session::class.java) } catch (e: RestClientException) {
            throw if (e is HttpClientErrorException) e else SessaoIndisponivelException(e)
        }
        val session = response.body ?: throw Exception("Nao foi possivel obter sessao no Service Layer")
        session.routeCookie = extractRouteCookie(response.headers)
        return session
    }

    /**
     * Captura cookies de roteamento (ex.: ROUTEID) que um load balancer com
     * sticky session na frente do Service Layer devolve no login, alem do
     * B1SESSION (que ja montamos manualmente a partir do sessionId).
     */
    private fun extractRouteCookie(headers: HttpHeaders): String? {
        return headers[HttpHeaders.SET_COOKIE]
            ?.mapNotNull { it.substringBefore(';').trim().takeIf { c -> !c.startsWith("B1SESSION", ignoreCase = true) } }
            ?.filter { it.isNotBlank() }
            ?.joinToString("; ")
            ?.takeIf { it.isNotBlank() }
    }

    private fun shouldRefresh(session: Session): Boolean {
        if (session.isExpire()) {
            return true
        }

        val timeoutInMillis = session.sessionTimeout * 60 * 1000L
        val elapsed = Date().time - session.date.time
        val refreshWindow = calculateRefreshWindow(timeoutInMillis)
        return elapsed >= timeoutInMillis - refreshWindow
    }

    private fun calculateRefreshWindow(timeoutInMillis: Long): Long {
        val twoMinutes = 2 * 60 * 1000L
        val halfTimeout = timeoutInMillis / 2
        return minOf(twoMinutes, maxOf(5_000L, halfTimeout))
    }

    private fun isSessionInvalid(ex: HttpClientErrorException): Boolean {
        val status = ex.statusCode.value()
        return status == 401 || status == 403
    }

    private companion object {
        /** Com a sessao ainda valida, intervalo entre tentativas de renovar: cada uma pode levar o limite do login. */
        const val PAUSA_RENOVACAO = 15_000_000_000L
    }
}
