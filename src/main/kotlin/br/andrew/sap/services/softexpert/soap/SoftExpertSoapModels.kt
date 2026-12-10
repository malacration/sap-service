package br.andrew.sap.services.softexpert.soap

/*
 * DTOs das 3 operacoes SOAP do SoftExpert usadas pelo sap-rovema. Os nomes dos
 * elementos XML seguem os WSDLs de referencia em src/main/resources/wsdl
 * (workflow = urn:workflow / wf_ws.php, document = urn:document / dc_ws.php).
 */

/** urn:workflow#newWorkflowEditData */
data class NewWorkflowEditDataRequest(
    val processId: String,
    val workflowTitle: String,
    /** EntityList: so e enviado quando nao nulo (como no stub Axis). */
    val entities: List<WorkflowEntity>? = null,
)

/** EntityArray: EntityID + EntityAttributeList (EntityAttributeID/EntityAttributeValue). */
data class WorkflowEntity(
    val entityId: String,
    val attributes: List<WorkflowEntityAttribute> = emptyList(),
)

data class WorkflowEntityAttribute(val id: String, val value: String)

data class NewWorkflowEditDataResponse(
    val status: String?,
    val code: String?,
    val detail: String?,
    val recordKey: String?,
    val recordId: String?,
)

/** urn:workflow#newAssocDocument */
data class NewAssocDocumentRequest(
    val workflowId: String,
    val activityId: String,
    val documentId: String,
)

data class NewAssocDocumentResponse(
    val status: String?,
    val code: String?,
    val detail: String?,
)

/** urn:document#newDocument2. Attributes, RevisionMembers e Keywords seguem vazios. */
data class NewDocument2Request(
    val categoryId: String,
    val title: String,
    val summary: String,
    /** yyyy-MM-dd */
    val date: String,
    val files: List<SoftExpertFile>,
    val documentId: String = "",
    val responsibleUserId: String = "",
    val templateId: String = "",
    val languageId: String = "",
    val revisionId: String = "",
)

/** File: Content e xsd:base64Binary. toString nao expoe o conteudo. */
class SoftExpertFile(
    val name: String,
    val content: ByteArray,
    val container: String = "",
) {
    override fun toString(): String = "SoftExpertFile(name=$name, size=${content.size}, container=$container)"
}

data class NewDocument2Response(
    val status: String?,
    val code: String?,
    val detail: String?,
    val recordId: String?,
)

/** Falha tecnica na chamada SOAP (HTTP != 2xx, SOAP Fault, XML invalido ou inesperado). */
open class SoftExpertSoapException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class SoftExpertSoapFaultException(
    val faultCode: String?,
    val faultString: String?,
    val httpStatus: Int,
) : SoftExpertSoapException(
    "SOAP Fault do SoftExpert (HTTP $httpStatus): ${faultString ?: "sem faultstring"}" +
        (faultCode?.let { " [$it]" } ?: "")
)
