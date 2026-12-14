package br.andrew.sap.services.softexpert.soap

import br.andrew.sap.services.softexpert.soap.SoftExpertSoapXml.Parsed
import org.springframework.http.MediaType
import org.springframework.http.client.ClientHttpResponse
import org.springframework.web.client.RestClient
import java.net.URI

/** Enderecos reais dos web services (ja com o host resolvido por SoapConfig). */
data class SoftExpertEndpoints(val workflow: URI, val document: URI)

/**
 * Cliente SOAP 1.1 do SoftExpert sem Apache Axis: envelope montado por [SoftExpertSoapXml],
 * transporte via [RestClient] (Basic auth e timeouts configurados em SoapConfig).
 *
 * Nunca loga envelope, credenciais ou conteudo base64. Falhas tecnicas (HTTP != 2xx,
 * SOAP Fault, XML invalido) viram [SoftExpertSoapException]; o tratamento de
 * `Status != SUCCESS` fica nos services, como antes.
 */
class SoftExpertSoapClient(
    private val restClient: RestClient,
    private val endpoints: SoftExpertEndpoints,
) {

    fun newWorkflowEditData(request: NewWorkflowEditDataRequest): NewWorkflowEditDataResponse =
        call(endpoints.workflow, SoftExpertSoapXml.WORKFLOW_NS, "newWorkflowEditData",
            SoftExpertSoapXml.newWorkflowEditData(request)
        ).let {
            NewWorkflowEditDataResponse(
                status = it.text("Status"),
                code = it.text("Code"),
                detail = it.text("Detail"),
                recordKey = it.text("RecordKey"),
                recordId = it.text("RecordID"),
            )
        }

    fun newAssocDocument(request: NewAssocDocumentRequest): NewAssocDocumentResponse =
        call(endpoints.workflow, SoftExpertSoapXml.WORKFLOW_NS, "newAssocDocument",
            SoftExpertSoapXml.newAssocDocument(request)
        ).let {
            NewAssocDocumentResponse(
                status = it.text("Status"),
                code = it.text("Code"),
                detail = it.text("Detail"),
            )
        }

    fun newDocument2(request: NewDocument2Request): NewDocument2Response =
        call(endpoints.document, SoftExpertSoapXml.DOCUMENT_NS, "newDocument2",
            SoftExpertSoapXml.newDocument2(request)
        ).let {
            NewDocument2Response(
                status = it.text("Status"),
                code = it.text("Code"),
                detail = it.text("Detail"),
                recordId = it.text("RecordID"),
            )
        }

    private fun call(uri: URI, namespace: String, operation: String, envelope: ByteArray): Parsed.Operation =
        restClient.post()
            .uri(uri)
            .contentType(TEXT_XML_UTF8)
            .accept(MediaType.TEXT_XML)
            // Axis enviava o SOAPAction entre aspas (SOAP 1.1, secao 6.1.1).
            .header(SOAP_ACTION, "\"$namespace#$operation\"")
            .body(envelope)
            .exchange { _, response -> handle(response, namespace, operation) }
            ?: throw SoftExpertSoapException("SoftExpert $operation: resposta vazia")

    private fun handle(response: ClientHttpResponse, namespace: String, operation: String): Parsed.Operation {
        val status = response.statusCode
        val body = readLimited(response, operation)
        val parsed = try {
            SoftExpertSoapXml.parse(body, namespace, operation)
        } catch (e: SoftExpertSoapException) {
            if (!status.is2xxSuccessful)
                throw SoftExpertSoapException("SoftExpert $operation respondeu HTTP ${status.value()}", e)
            throw SoftExpertSoapException("SoftExpert $operation: ${e.message}", e)
        }
        return when (parsed) {
            is Parsed.Fault -> throw SoftExpertSoapFaultException(parsed.code, parsed.message, status.value())
            is Parsed.Operation -> {
                if (!status.is2xxSuccessful)
                    throw SoftExpertSoapException("SoftExpert $operation respondeu HTTP ${status.value()}")
                parsed
            }
        }
    }

    private fun readLimited(response: ClientHttpResponse, operation: String): ByteArray {
        val bytes = response.body.readNBytes(MAX_RESPONSE_BYTES + 1)
        if (bytes.size > MAX_RESPONSE_BYTES)
            throw SoftExpertSoapException("SoftExpert $operation: resposta maior que $MAX_RESPONSE_BYTES bytes")
        return bytes
    }

    companion object {
        const val SOAP_ACTION = "SOAPAction"
        val TEXT_XML_UTF8: MediaType = MediaType("text", "xml", Charsets.UTF_8)

        /** As respostas destas operacoes sao pequenas (Status/Code/Detail/IDs). */
        const val MAX_RESPONSE_BYTES = 1024 * 1024
    }
}
