package br.andrew.sap.infrastructure.configurations.softexpert

/**
 * O `HttpClient` do JDK (transporte do cliente SOAP do SoftExpert) tem diagnosticos ligados por
 * system property que escrevem os headers da requisicao — inclusive `Authorization` (API key do SE
 * ou `Basic user:senha`) — no System.Logger / stderr, fora do controle do logback:
 * - `jdk.httpclient.HttpClient.log` (`headers`, `all`, `frames`, ...);
 * - `jdk.internal.httpclient.debug` e `jdk.internal.httpclient.hpack.debug`.
 *
 * Esses valores sao lidos uma vez, na inicializacao das classes internas do JDK, e nao podem ser
 * desligados depois. Por isso a regra e falhar fechado: se qualquer um estiver ligado, a aplicacao
 * nao sobe. A mensagem cita so o nome da propriedade, nunca o valor.
 */
object JdkHttpClientDiagnostics {

    const val LOG = "jdk.httpclient.HttpClient.log"
    const val DEBUG = "jdk.internal.httpclient.debug"
    const val HPACK_DEBUG = "jdk.internal.httpclient.hpack.debug"

    val PROPERTIES = listOf(LOG, DEBUG, HPACK_DEBUG)

    /** Propriedades de diagnostico ligadas (vazio = seguro). */
    fun enabled(property: (String) -> String? = System::getProperty): List<String> =
        PROPERTIES.filter { name ->
            val value = property(name)?.trim()
            !value.isNullOrEmpty() && !value.equals("false", ignoreCase = true)
        }

    fun requireDisabled(property: (String) -> String? = System::getProperty) {
        val enabled = enabled(property)
        check(enabled.isEmpty()) {
            "Diagnostico do HttpClient do JDK ligado (${enabled.joinToString()}): ele registraria o header " +
                "Authorization do SoftExpert. Remova a(s) system property(ies) para subir a aplicacao."
        }
    }
}
