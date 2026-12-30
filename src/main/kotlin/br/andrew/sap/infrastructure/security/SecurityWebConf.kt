package br.andrew.sap.infrastructure.security

import br.andrew.sap.infrastructure.security.otp.OneTimePasswordAuthenticationProvider
import br.andrew.sap.infrastructure.security.jwt.JwtAuthenticationFilter
import br.andrew.sap.infrastructure.security.jwt.JwtHandler
import br.andrew.sap.infrastructure.security.jwt.JwtSecretBean
import br.andrew.sap.infrastructure.security.keycloak.KeycloakAuthenticationFilter
import br.andrew.sap.infrastructure.security.keycloak.KeycloakJwtService
import br.andrew.sap.infrastructure.security.keycloak.KeycloakProperties
import br.andrew.sap.infrastructure.security.keycloak.KeycloakProvisioningEntryPoint
import br.andrew.sap.infrastructure.security.keycloak.KeycloakUserMapper
import br.andrew.sap.infrastructure.security.otp.DisableOneTimePasswordAuthenticationFilter
import br.andrew.sap.infrastructure.security.otp.OneTimePasswordAuthenticationFilter
import br.andrew.sap.infrastructure.security.password.UserPasswordAuthenticationFilter
import br.andrew.sap.services.security.OneTimePasswordService
import br.andrew.sap.services.security.UserJwtService
import br.andrew.sap.services.security.interfaces.RuleService
import br.andrew.sap.services.security.UserPasswordService
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.AuthenticationProvider
import org.springframework.security.authentication.ProviderManager
import org.springframework.security.authentication.dao.DaoAuthenticationProvider
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.DefaultSecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter


@Configuration
@EnableWebSecurity
class SecurityWebConf(
    @Value("\${spring.security.disable:false}") val disable: Boolean,
    @Value("\${server.servlet.context-path:''}") val context: String,
    jwtSecretBean : JwtSecretBean,
    private val ruleService: RuleService,
    private val userPasswordService: UserPasswordService,
    private val otpService : OneTimePasswordService,
    private val keycloakProperties : KeycloakProperties,
    private val keycloakJwtService : KeycloakJwtService,
    private val keycloakUserMapper : KeycloakUserMapper,
    private val corsConfig : CorsConfig,
    /** Opcional (nullable = nao obrigatorio): sem o bean, ou desligado, nada muda. Teste local/homolog. */
    private val segurancaDesativadaContasPagar : SegurancaDesativadaContasPagar?
)  {

    private val jwtHandler = JwtHandler(jwtSecretBean)
    private val userService = UserJwtService()

    init {
        // Diz qual implementacao esta de fato aplicando as regras (arquivo ou SAP).
        org.slf4j.LoggerFactory.getLogger(SecurityWebConf::class.java)
            .info("Regras de acesso servidas por {}", ruleService.javaClass.simpleName)
    }

    @Bean
    fun authorizationRequestRepository(http : HttpSecurity): DefaultSecurityFilterChain {
        val authManager : AuthenticationManager = ProviderManager(
            OneTimePasswordAuthenticationProvider()
        )
        return if(disable) {
            http.csrf {
                    it.disable()
                }.authorizeHttpRequests {
                    it.anyRequest().permitAll()
                }.addFilterBefore(DisableOneTimePasswordAuthenticationFilter(authManager,jwtHandler),UsernamePasswordAuthenticationFilter::class.java)
                .addFilterBefore(JwtAuthenticationFilter(jwtHandler,disable), DisableOneTimePasswordAuthenticationFilter::class.java)
                .cors(corsConfig.customizer)
                .build()
        }
        else{
            http.sessionManagement{it.sessionCreationPolicy(SessionCreationPolicy.STATELESS)}
                .authenticationProvider(OneTimePasswordAuthenticationProvider())
                .addFilterBefore(
                    JwtAuthenticationFilter(jwtHandler,disable),
                    UsernamePasswordAuthenticationFilter::class.java)
                .addFilterBefore(
                    KeycloakAuthenticationFilter(keycloakProperties,keycloakJwtService,keycloakUserMapper),
                    JwtAuthenticationFilter::class.java)
                .addFilterBefore(
                    OneTimePasswordAuthenticationFilter(authManager,jwtHandler,otpService),
                    JwtAuthenticationFilter::class.java)
                .addFilterBefore(
                    UserPasswordAuthenticationFilter(authManager,jwtHandler,userPasswordService),
                    OneTimePasswordAuthenticationFilter::class.java)
                .addFilterAfter(
                    RoleBasedAuthorizationFilter(ruleService,context),
                    OneTimePasswordAuthenticationFilter::class.java)
                .apply {
                    // SAP_ROVEMA_SECURITY_DISABLED (teste local/homolog): so POST na consulta de contas a pagar,
                    // antes das regras (RoleBasedAuthorizationFilter), que continuam valendo.
                    if (segurancaDesativadaContasPagar?.ativa == true)
                        addFilterBefore(SegurancaDesativadaContasPagarFilter(), RoleBasedAuthorizationFilter::class.java)
                }
                .authorizeHttpRequests { it
                    // antes do permitAll de /business-partners/key/**: gerar o link publico de um cliente exige login
                    .requestMatchers("/business-partners/key/*/create").authenticated()
                    .requestMatchers(
                        "/",
                        "/ws",
                        "/ws/**",
                        "/auth/config",
                        "/otp/login",
                        "/state**/**",
                        "/city**/**",
                        "/otp/cpf-cnpj/**",
                        "/business-partners/key/**",
                        "/business-partners/cpf-cnpj/contact/**",
                        "/business-partners/key/*/attachment",
                        "/invoice/cardcode/*/payment/**",
                        "/installment/*/paid",
                        "/barter/**",
                        "/logar",
                    ).permitAll()
                    .requestMatchers(HttpMethod.POST,
                        "/business-partners/key/**",
                        "/business-partners/key/*/attachment",
                        "/logar",
                        "/change-password",
                        "/otp/login")
                    .permitAll()
                    .requestMatchers(HttpMethod.OPTIONS,"/**")
                    .permitAll()
                    .anyRequest().authenticated()
                }
                .exceptionHandling { it.authenticationEntryPoint(KeycloakProvisioningEntryPoint()) }
                .csrf { it.disable() }
                .cors(corsConfig.customizer)
                .build()
        }
    }

    fun passwordEncoder(): PasswordEncoder {
        return BCryptPasswordEncoder()
    }

    fun authenticationProvider(): AuthenticationProvider {
        val authProvider = DaoAuthenticationProvider(userService)
        authProvider.setPasswordEncoder(passwordEncoder())
        return authProvider
    }

}
