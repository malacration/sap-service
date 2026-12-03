package br.andrew.sap.infrastructure.configurations.softexpert

import br.andrew.sap.document.DocumentoBindingStub
import br.andrew.sap.document.DocumentoLocator
import br.andrew.sap.document.DocumentoPortType
import br.andrew.sap.workflow.WorkflowBindingStub
import br.andrew.sap.workflow.WorkflowLocator
import br.andrew.sap.workflow.WorkflowPortType
import org.apache.axis.client.Stub
import org.apache.axis.transport.http.HTTPConstants
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.util.UriComponentsBuilder
import java.net.URI
import java.net.URL
import java.util.Hashtable


/**
 * Stubs Axis 1.4 do SoftExpert (workflow e documento).
 *
 * Autenticacao:
 * - `softexpert.api.authorization` preenchida: API key do API Gateway enviada crua em
 *   `Authorization: <valor>` (sem `Bearer`) e SEM user/password, para que exista um unico header
 *   `Authorization` (o Axis gera `Authorization: Basic ...` sempre que ha username).
 * - vazia: HTTP Basic com `soft.expert.user` / `soft.expert.password` (comportamento anterior).
 */
@Configuration
class SoapConfig(val envrioment : SoftExpertEnvrioment) {

    private val logger = LoggerFactory.getLogger(SoapConfig::class.java)

    private val apiKey: String? = envrioment.authorization.trim().ifEmpty { null }?.also {
        // O HTTPSender do Axis escreve os headers crus no socket: CR/LF permitiria injetar headers.
        require(it.none { c -> c == '\r' || c == '\n' }) {
            "softexpert.api.authorization contem quebra de linha; valor rejeitado (nao exibido)."
        }
    }

    init {
        // Antes de criar os stubs: o Axis loga o header Authorization em DEBUG.
        AxisLogGuard.install()
        if (apiKey != null)
            logger.info("SoftExpert SOAP: autenticacao por API key (softexpert.api.authorization) no header Authorization.")
        else
            logger.info("SoftExpert SOAP: autenticacao HTTP Basic (soft.expert.user/password); softexpert.api.authorization vazia.")
    }

    @Bean
    fun workFlowBinding(): WorkflowPortType = workflowStub(getUrl(WorkflowLocator().workflowPortAddress))

    @Bean
    fun documentBinding(): DocumentoPortType = documentStub(getUrl(DocumentoLocator().documentoPortAddress))

    internal fun workflowStub(url: URL): WorkflowBindingStub =
        WorkflowBindingStub(url, WorkflowLocator()).also { configureAuth(it) }

    internal fun documentStub(url: URL): DocumentoBindingStub =
        DocumentoBindingStub(url, DocumentoLocator()).also { configureAuth(it) }

    /**
     * Os stubs gerados copiam as propriedades do `_setProperty` para cada `Call`; o HTTPSender do
     * Axis envia o conteudo de [HTTPConstants.REQUEST_HEADERS] como headers HTTP da requisicao.
     */
    internal fun configureAuth(stub: Stub) {
        if (apiKey != null) {
            stub._setProperty(
                HTTPConstants.REQUEST_HEADERS,
                Hashtable<String, String>().apply { put(HTTPConstants.HEADER_AUTHORIZATION, apiKey) }
            )
        } else {
            stub.username = envrioment.user
            stub.password = envrioment.password
        }
    }

    /**
     * Endereco do WSDL com o host trocado por `soft.expert.host` (quando diferente de `windson`).
     * Aceita host puro (`rovema.softexpert.app`) ou URL (`https://rovema.softexpert.app`); da URL
     * usa so host e porta explicita — esquema (https) e path `/apigateway/...` vem sempre do WSDL.
     */
    fun getUrl(initialUri : String): URL {
        val builder = UriComponentsBuilder.fromHttpUrl(initialUri)
        if(envrioment.host != "windson") {
            val host = envrioment.host.trim()
            if (host.contains("://")) {
                val uri = URI(host)
                requireNotNull(uri.host) { "soft.expert.host invalido: $host" }
                builder.host(uri.host)
                if (uri.port != -1) builder.port(uri.port)
            } else {
                builder.host(host)
            }
        }
        return URL(builder.toUriString())
    }
}
