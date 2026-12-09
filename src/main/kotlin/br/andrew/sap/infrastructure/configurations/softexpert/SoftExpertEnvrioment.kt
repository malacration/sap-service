package br.andrew.sap.infrastructure.configurations.softexpert

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration


@Configuration
class SoftExpertEnvrioment(
    @Value("\${soft.expert.host:windson}") val host : String,
    @Value("\${soft.expert.user:windson}") val user : String,
    @Value("\${soft.expert.password:windson}") val password : String,
    /**
     * API key do API Gateway do SoftExpert (JWT gerado na interface do SE). Quando preenchida, vai
     * crua no header `Authorization` (sem `Bearer`) de toda chamada SOAP e substitui o HTTP Basic
     * de user/password (o SE passou a exigir MFA para login com senha). Vazia = HTTP Basic.
     */
    @Value("\${softexpert.api.authorization:}") val authorization : String) {

    override fun toString(): String =
        "SoftExpertEnvrioment(host=${redactUserInfo(host)}, authMode=${if (authorization.isBlank()) "basic" else "api-key"})"

    companion object {
        /** Antes do host (`[esquema://]user:senha@host`): tudo ate o ultimo `@` vira `***`. */
        private val USER_INFO = Regex("""^(\s*[A-Za-z][A-Za-z0-9+.-]*://)?[^/?#]*@""")

        fun redactUserInfo(host: String): String = USER_INFO.replace(host, "$1***@")
    }
}
