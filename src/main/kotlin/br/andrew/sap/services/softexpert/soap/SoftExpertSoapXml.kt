package br.andrew.sap.services.softexpert.soap

import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.stream.XMLOutputFactory
import javax.xml.stream.XMLStreamWriter

/**
 * Montagem dos envelopes SOAP 1.1 (document/literal) e leitura segura das respostas.
 *
 * Todo valor passa por [XMLStreamWriter.writeCharacters], que escapa `<`, `>` e `&`;
 * nenhum valor e interpolado em string. Caracteres proibidos em XML 1.0 (controles
 * como U+0000) sao removidos, pois tornariam o envelope invalido.
 *
 * A leitura desabilita DOCTYPE, entidades externas e XInclude (protecao XXE / billion laughs).
 */
object SoftExpertSoapXml {
    const val SOAP_ENV_NS = "http://schemas.xmlsoap.org/soap/envelope/"
    const val WORKFLOW_NS = "urn:workflow"
    const val DOCUMENT_NS = "urn:document"
    private const val XSI_NS = "http://www.w3.org/2001/XMLSchema-instance"

    private const val URN_PREFIX = "urn"
    private const val SOAP_PREFIX = "soapenv"

    // ---------------------------------------------------------------- envelopes

    fun newWorkflowEditData(request: NewWorkflowEditDataRequest): ByteArray =
        envelope(WORKFLOW_NS, "newWorkflowEditData") {
            element("ProcessID", request.processId)
            element("WorkflowTitle", request.workflowTitle)
            request.entities?.let { entities ->
                group("EntityList") {
                    entities.forEach { entity ->
                        group("Entity") {
                            element("EntityID", entity.entityId)
                            group("EntityAttributeList") {
                                entity.attributes.forEach { attribute ->
                                    group("EntityAttribute") {
                                        element("EntityAttributeID", attribute.id)
                                        element("EntityAttributeValue", attribute.value)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

    fun newAssocDocument(request: NewAssocDocumentRequest): ByteArray =
        envelope(WORKFLOW_NS, "newAssocDocument") {
            element("WorkflowID", request.workflowId)
            element("ActivityID", request.activityId)
            element("DocumentID", request.documentId)
        }

    fun newDocument2(request: NewDocument2Request): ByteArray =
        envelope(DOCUMENT_NS, "newDocument2") {
            element("CategoryID", request.categoryId)
            element("DocumentID", request.documentId)
            element("Title", request.title)
            element("Summary", request.summary)
            element("Date", request.date)
            group("Attributes") {}
            element("ResponsibleUserID", request.responsibleUserId)
            group("RevisionMembers") {}
            element("TemplateID", request.templateId)
            group("Files") {
                request.files.forEach { file ->
                    group("item") {
                        element("Name", file.name)
                        rawElement("Content", Base64.getEncoder().encodeToString(file.content))
                        element("Container", file.container)
                    }
                }
            }
            group("Keywords") {}
            element("LanguageID", request.languageId)
            element("RevisionID", request.revisionId)
        }

    private class BodyWriter(private val xml: XMLStreamWriter, private val namespace: String) {
        fun element(name: String, value: String) {
            xml.writeStartElement(URN_PREFIX, name, namespace)
            writeText(sanitize(value))
            xml.writeEndElement()
        }

        /** Apenas para conteudo ja seguro (ex.: base64). Ainda assim passa pelo escape do writer. */
        fun rawElement(name: String, value: String) {
            xml.writeStartElement(URN_PREFIX, name, namespace)
            xml.writeCharacters(value)
            xml.writeEndElement()
        }

        /**
         * CR literal seria normalizado para LF pelo parser do servidor (XML 1.0, secao 2.11),
         * alterando o dado do SAP ("A\r\nB" chegaria como "A\nB"). Por isso cada CR sai como
         * referencia de caractere `&#xD;`, que sobrevive a normalizacao. TAB e LF em conteudo
         * de elemento sao preservados pelo parser; nenhum valor e escrito em atributo.
         */
        private fun writeText(value: String) {
            var inicio = 0
            var cr = value.indexOf('\r')
            while (cr >= 0) {
                if (cr > inicio) xml.writeCharacters(value.substring(inicio, cr))
                xml.writeEntityRef("#xD")
                inicio = cr + 1
                cr = value.indexOf('\r', inicio)
            }
            if (inicio < value.length) xml.writeCharacters(value.substring(inicio))
        }

        fun group(name: String, children: BodyWriter.() -> Unit) {
            xml.writeStartElement(URN_PREFIX, name, namespace)
            children()
            xml.writeEndElement()
        }
    }

    private fun envelope(namespace: String, operation: String, body: BodyWriter.() -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        val xml = XMLOutputFactory.newFactory().createXMLStreamWriter(out, Charsets.UTF_8.name())
        try {
            xml.writeStartDocument(Charsets.UTF_8.name(), "1.0")
            xml.writeStartElement(SOAP_PREFIX, "Envelope", SOAP_ENV_NS)
            xml.writeNamespace(SOAP_PREFIX, SOAP_ENV_NS)
            xml.writeNamespace(URN_PREFIX, namespace)
            xml.writeStartElement(SOAP_PREFIX, "Body", SOAP_ENV_NS)
            xml.writeStartElement(URN_PREFIX, operation, namespace)
            BodyWriter(xml, namespace).body()
            xml.writeEndElement() // operation
            xml.writeEndElement() // Body
            xml.writeEndElement() // Envelope
            xml.writeEndDocument()
            xml.flush()
        } finally {
            xml.close()
        }
        return out.toByteArray()
    }

    /** Remove caracteres que nao podem aparecer em XML 1.0 (nem escapados). */
    internal fun sanitize(value: String): String {
        if (value.all(::isXmlChar)) return value
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            if (isXmlCodePoint(cp)) sb.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    private fun isXmlChar(c: Char): Boolean =
        c == '\t' || c == '\n' || c == '\r' || (c in ' '..'�' && c != '￾')

    private fun isXmlCodePoint(cp: Int): Boolean =
        cp == 0x9 || cp == 0xA || cp == 0xD ||
            cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF

    // ---------------------------------------------------------------- respostas

    /** Resposta SOAP analisada: ou um Fault, ou o elemento `<operacao>Response`. */
    sealed interface Parsed {
        data class Fault(val code: String?, val message: String?) : Parsed
        class Operation(private val element: Element) : Parsed {
            /**
             * Texto exato do filho direto (por nome local, qualificado ou nao), como o Axis
             * desserializava um xsd:string: sem trim, elemento vazio vira "", elemento ausente
             * ou xsi:nil="true" vira null. Assim `Status != "SUCCESS"` continua estrito e os
             * IDs repassados ao SoftExpert nao sao alterados.
             */
            fun text(name: String): String? {
                val filho = element.childElements().firstOrNull { it.localName == name } ?: return null
                if (filho.getAttributeNS(XSI_NS, "nil").let { it == "true" || it == "1" }) return null
                return filho.textContent
            }
        }
    }

    /**
     * Le o envelope com parser endurecido. Lanca [SoftExpertSoapException] para XML invalido,
     * DOCTYPE, envelope ausente ou operacao de resposta inesperada.
     */
    fun parse(body: ByteArray, namespace: String, operation: String): Parsed {
        val root = try {
            secureFactory().newDocumentBuilder().also { it.setErrorHandler(SilentErrorHandler) }
                .parse(InputSource(ByteArrayInputStream(body))).documentElement
        } catch (e: SAXException) {
            throw SoftExpertSoapException("XML invalido recebido do SoftExpert", e)
        } catch (e: IOException) {
            throw SoftExpertSoapException("XML invalido recebido do SoftExpert", e)
        }
        if (root.localName != "Envelope" || root.namespaceURI != SOAP_ENV_NS)
            throw SoftExpertSoapException("Envelope SOAP ausente na resposta do SoftExpert")
        val soapBody = root.childElements().firstOrNull { it.localName == "Body" && it.namespaceURI == SOAP_ENV_NS }
            ?: throw SoftExpertSoapException("Corpo SOAP ausente na resposta do SoftExpert")
        soapBody.childElements().firstOrNull { it.localName == "Fault" }?.let { fault ->
            fun text(name: String) = fault.childElements().firstOrNull { it.localName == name }
                ?.textContent?.trim()?.takeIf { it.isNotEmpty() }
            return Parsed.Fault(text("faultcode"), text("faultstring"))
        }
        val responseName = "${operation}Response"
        val response = soapBody.childElements().firstOrNull { it.localName == responseName }
            ?: throw SoftExpertSoapException("Resposta SOAP inesperada: $responseName ausente")
        // Aceita o namespace da operacao ou elemento nao qualificado; outro namespace e rejeitado.
        if (response.namespaceURI != null && response.namespaceURI != namespace)
            throw SoftExpertSoapException("Resposta SOAP inesperada: $responseName fora de $namespace")
        return Parsed.Operation(response)
    }

    private fun secureFactory(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isXIncludeAware = false
        isExpandEntityReferences = false
        isValidating = false
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
    }

    /** Evita que o parser padrao escreva erros no stderr; a falha vira excecao. */
    private object SilentErrorHandler : ErrorHandler {
        override fun warning(exception: SAXParseException) {}
        override fun error(exception: SAXParseException) = throw exception
        override fun fatalError(exception: SAXParseException) = throw exception
    }

    private fun Element.childElements(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
}
