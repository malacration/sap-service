package br.andrew.sap.infrastructure.security.otp

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.security.AuthenticationHandler
import br.andrew.sap.infrastructure.security.jwt.JwtHandler
import br.andrew.sap.model.authentication.OtpCpfCnpj
import br.andrew.sap.services.security.OneTimePasswordService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.core.Authentication
import org.springframework.security.web.authentication.AbstractAuthenticationProcessingFilter
import org.springframework.http.HttpMethod
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import java.util.stream.Collectors


class OneTimePasswordAuthenticationFilter(authManager: AuthenticationManager,
                                          jwtHandler: JwtHandler,
                                          val otpService : OneTimePasswordService
) : AbstractAuthenticationProcessingFilter(
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/otp/login")
) {
    init {
        this.authenticationManager = authManager
        this.setAuthenticationSuccessHandler(AuthenticationHandler(jwtHandler))
    }

    override fun attemptAuthentication(request: HttpServletRequest, response: HttpServletResponse): Authentication? {
        val json = request.reader.lines().collect(Collectors.joining(System.lineSeparator()))
        val mapper = JacksonMappers.kotlin()
        val user = mapper.readValue(json, OtpCpfCnpj::class.java).getUser()
        if(!otpService.checkPassword(user))
            throw Exception("Erro ao validar OTP")
        return getAuthenticationManager().authenticate(user)
    }
}