package br.andrew.sap.infrastructure.security.password

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.security.AuthenticationHandler
import br.andrew.sap.infrastructure.security.jwt.JwtHandler
import br.andrew.sap.model.authentication.UserPassword
import br.andrew.sap.services.security.UserPasswordService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.core.Authentication
import org.springframework.security.core.AuthenticationException
import org.springframework.security.web.authentication.AbstractAuthenticationProcessingFilter
import org.springframework.http.HttpMethod
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import java.util.stream.Collectors

class UserPasswordAuthenticationFilter(authManager: AuthenticationManager,
                                       jwtHandler: JwtHandler,
                                       val service : UserPasswordService
) : AbstractAuthenticationProcessingFilter(
    PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/logar")
) {
    init {
        this.authenticationManager = authManager
        val handler = AuthenticationHandler(jwtHandler)
        this.setAuthenticationSuccessHandler(handler)
        this.setAuthenticationFailureHandler(handler)
    }

    override fun attemptAuthentication(request: HttpServletRequest, response: HttpServletResponse): Authentication? {
        val json = request.reader.lines().collect(Collectors.joining(System.lineSeparator()))
        val mapper = JacksonMappers.kotlin()
        val userPassword = mapper.readValue(json, UserPassword::class.java)
        return getAuthenticationManager().authenticate(service.login(userPassword))
    }
}