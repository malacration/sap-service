package br.andrew.sap.infrastructure.security.keycloak

import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.core.AuthenticationException
import org.springframework.security.web.AuthenticationEntryPoint

/** Atributo da request onde o filtro guarda o motivo do provisionamento SSO incompleto. */
const val PROVISIONING_ERROR_ATTR = "keycloak_provisioning_error"

/** Marcado pelo filtro quando as chaves do Keycloak nao puderam ser lidas. */
const val SSO_FORA_DO_AR_ATTR = "keycloak_fora_do_ar"

/**
 * Requisicao nao autenticada numa rota protegida:
 *  - login do SSO incompleto (sem codigo de colaborador / sem role, marcado pelo [KeycloakAuthenticationFilter]): 403 com o motivo;
 *    entrar de novo nao resolve;
 *  - chaves do SSO fora do ar: 503, sem levar ao login;
 *  - sem token, ou com token vencido ou invalido: 401, e a tela leva ao login.
 *
 * Rotas publicas continuam acessiveis mesmo com um token ruim presente.
 */
class KeycloakProvisioningEntryPoint : AuthenticationEntryPoint {

    override fun commence(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authException: AuthenticationException,
    ) {
        if (response.isCommitted) return
        val message = request.getAttribute(PROVISIONING_ERROR_ATTR) as? String
        when {
            message != null -> responder(response, HttpServletResponse.SC_FORBIDDEN, "text/plain", message)
            request.getAttribute(SSO_FORA_DO_AR_ATTR) == true ->
                responder(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "application/json", """{"mensagem":"O serviço de login está indisponível. Aguarde alguns instantes e tente novamente."}""")
            // sendError (ex.: a recusa por papel) passa de novo por aqui, sem o usuario: ele esta logado, e continua 403
            request.dispatcherType == DispatcherType.ERROR ->
                responder(response, HttpServletResponse.SC_FORBIDDEN, "application/json", """{"mensagem":"Você não tem permissão para acessar este recurso."}""")
            else -> {
                response.setHeader("WWW-Authenticate", "Bearer")
                // escrito direto: o sendError voltaria pelo caso acima e viraria 403
                responder(response, HttpServletResponse.SC_UNAUTHORIZED, "application/json", """{"mensagem":"Sua sessão expirou. Entre de novo para continuar."}""")
            }
        }
    }

    private fun responder(response: HttpServletResponse, status: Int, tipo: String, corpo: String) {
        response.status = status
        response.contentType = "$tipo;charset=UTF-8"
        response.writer.write(corpo)
        response.writer.flush()
    }
}
