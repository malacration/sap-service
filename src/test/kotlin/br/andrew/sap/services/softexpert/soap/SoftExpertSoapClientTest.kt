package br.andrew.sap.services.softexpert.soap

import br.andrew.sap.infrastructure.configurations.softexpert.SoapConfig
import br.andrew.sap.infrastructure.configurations.softexpert.SoftExpertEnvrioment
import br.andrew.sap.services.softexpert.DocumentExpertService
import br.andrew.sap.services.softexpert.WorkFlowService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.match.MockRestRequestMatchers.xpath
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import java.net.URI
import java.util.Base64

/** Nenhuma requisicao sai da JVM: o MockRestServiceServer substitui o request factory. */
class SoftExpertSoapClientTest {

    private val env = SoftExpertEnvrioment("windson", "usuario.se", "s3nh@!", "")
    private val config = SoapConfig(env)
    private val builder = config.configure(RestClient.builder())
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val client = SoftExpertSoapClient(
        builder.build(),
        SoftExpertEndpoints(
            workflow = config.getUrl(SoapConfig.WORKFLOW_ADDRESS),
            document = config.getUrl(SoapConfig.DOCUMENT_ADDRESS),
        )
    )
    private val basic = "Basic " + Base64.getEncoder().encodeToString("usuario.se:s3nh@!".toByteArray())
    private val ns = mapOf("u" to "urn:workflow", "d" to "urn:document")

    @AfterEach
    fun verifica() = server.verify()

    @Test
    fun `newWorkflowEditData - path, SOAPAction, Content-Type e Basic auth`() {
        server.expect(requestTo("https://se.gruporovema.com.br/apigateway/se/ws/wf_ws.php"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(header("SOAPAction", "\"urn:workflow#newWorkflowEditData\""))
            .andExpect(header(HttpHeaders.CONTENT_TYPE, "text/xml;charset=UTF-8"))
            .andExpect(header(HttpHeaders.AUTHORIZATION, basic))
            .andExpect(xpath("//u:newWorkflowEditData/u:ProcessID", ns).string("assinatura-pedido"))
            .andExpect(xpath("//u:newWorkflowEditData/u:WorkflowTitle", ns).string("Pedido <1> & cia"))
            .andExpect(xpath("//u:Entity/u:EntityID", ns).string("dados"))
            .andExpect(xpath("//u:EntityAttribute/u:EntityAttributeValue", ns).string("O'Brien \"SA\""))
            .andRespond(withSuccess(resposta("urn:workflow", "newWorkflowEditData",
                "<Status>SUCCESS</Status><Code>1</Code><Detail>ok</Detail><RecordKey>9</RecordKey><RecordID>FXP-1</RecordID>"),
                MediaType.TEXT_XML))

        val resposta = WorkFlowService(client).criaFluxoAssinaatura("assinatura-pedido", "Pedido <1> & cia",
            mapOf("dados" to mapOf("cliente" to "O'Brien \"SA\"")))
        assertEquals("FXP-1", resposta.recordId)
        assertEquals("9", resposta.recordKey)
    }

    @Test
    fun `newWorkflowEditData com FAILURE mantem o erro do service`() {
        server.expect(requestTo(SoapConfig.WORKFLOW_ADDRESS))
            .andRespond(withSuccess(resposta("urn:workflow", "newWorkflowEditData",
                "<Status>FAILURE</Status><Code>56</Code><Detail>Processo inexistente</Detail><RecordKey/><RecordID/>"),
                MediaType.TEXT_XML))
        val erro = assertThrows<Exception> { WorkFlowService(client).criaFluxoAssinaatura("x", "t") }
        assertEquals("Erro SE Processo inexistente", erro.message)
    }

    @Test
    fun `newDocument2 e newAssocDocument usam os IDs retornados`() {
        val pdf = "%PDF-1.4 teste".toByteArray()
        server.expect(requestTo("https://se.gruporovema.com.br/apigateway/se/ws/dc_ws.php"))
            .andExpect(header("SOAPAction", "\"urn:document#newDocument2\""))
            .andExpect(header(HttpHeaders.AUTHORIZATION, basic))
            .andExpect(xpath("//d:newDocument2/d:CategoryID", ns).string("PEDIDO-VENDA2"))
            .andExpect(xpath("//d:Files/d:item/d:Content", ns).string(Base64.getEncoder().encodeToString(pdf)))
            .andExpect(xpath("//d:Files/d:item/d:Name", ns).string("Pedido 1.pdf"))
            .andRespond(withSuccess(resposta("urn:document", "newDocument2",
                "<Status>SUCCESS</Status><Code>1</Code><Detail/><RecordID>DOC-7</RecordID>"), MediaType.TEXT_XML))
        server.expect(requestTo(SoapConfig.WORKFLOW_ADDRESS))
            .andExpect(header("SOAPAction", "\"urn:workflow#newAssocDocument\""))
            .andExpect(xpath("//u:newAssocDocument/u:WorkflowID", ns).string("FXP-1"))
            .andExpect(xpath("//u:newAssocDocument/u:ActivityID", ns).string("dados"))
            .andExpect(xpath("//u:newAssocDocument/u:DocumentID", ns).string("DOC-7"))
            .andRespond(withSuccess(resposta("urn:workflow", "newAssocDocument",
                "<Status>SUCCESS</Status><Code>1</Code><Detail>ok</Detail>"), MediaType.TEXT_XML))

        val documento = DocumentExpertService(client).save("Pedido 1", "Pedido 1", "PEDIDO-VENDA2", pdf)
        assertEquals("DOC-7", documento.recordId)
        val fluxo = NewWorkflowEditDataResponse("SUCCESS", "1", null, "9", "FXP-1")
        assertEquals("SUCCESS", WorkFlowService(client).associa("dados", fluxo, documento).status)
    }

    @Test
    fun `status com espacos nao e SUCCESS`() {
        server.expect(requestTo(SoapConfig.WORKFLOW_ADDRESS))
            .andRespond(withSuccess(resposta("urn:workflow", "newWorkflowEditData",
                "<Status> SUCCESS</Status><Code>1</Code><Detail>espaco</Detail><RecordKey>9</RecordKey><RecordID>FXP-1</RecordID>"),
                MediaType.TEXT_XML))
        val erro = assertThrows<Exception> { WorkFlowService(client).criaFluxoAssinaatura("x", "t") }
        assertEquals("Erro SE espaco", erro.message)
    }

    @Test
    fun `IDs com espacos sao repassados ao newAssocDocument sem alteracao`() {
        server.expect(requestTo(SoapConfig.WORKFLOW_ADDRESS))
            .andExpect(xpath("//u:newAssocDocument/u:WorkflowID", ns).string(" FXP-1 "))
            .andExpect(xpath("//u:newAssocDocument/u:DocumentID", ns).string("DOC-7\t"))
            .andRespond(withSuccess(resposta("urn:workflow", "newAssocDocument",
                "<Status>SUCCESS</Status><Code>1</Code><Detail>ok</Detail>"), MediaType.TEXT_XML))
        val fluxo = NewWorkflowEditDataResponse("SUCCESS", "1", null, "9", " FXP-1 ")
        val documento = NewDocument2Response("SUCCESS", "1", null, "DOC-7\t")
        assertEquals("SUCCESS", WorkFlowService(client).associa("dados", fluxo, documento).status)
    }

    @Test
    fun `newAssocDocument com FAILURE mantem o erro do service`() {
        server.expect(requestTo(SoapConfig.WORKFLOW_ADDRESS))
            .andRespond(withSuccess(resposta("urn:workflow", "newAssocDocument",
                "<Status>FAILURE</Status><Code>12</Code><Detail>Atividade nao encontrada</Detail>"), MediaType.TEXT_XML))
        val erro = assertThrows<Exception> { WorkFlowService(client).associa("dados", "FXP-1", "DOC-7") }
        assertEquals("Erro SE Atividade nao encontrada", erro.message)
    }

    @Test
    fun `SOAP Fault com HTTP 500 vira excecao com a faultstring`() {
        server.expect(requestTo(SoapConfig.DOCUMENT_ADDRESS))
            .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.TEXT_XML).body(
                """<SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"><SOAP-ENV:Body>
                <SOAP-ENV:Fault><faultcode>SOAP-ENV:Server</faultcode><faultstring>Categoria invalida</faultstring>
                </SOAP-ENV:Fault></SOAP-ENV:Body></SOAP-ENV:Envelope>"""))
        val erro = assertThrows<SoftExpertSoapFaultException> {
            client.newDocument2(NewDocument2Request("X", "t", "", "2026-12-03",
                listOf(SoftExpertFile("a.pdf", "CONTEUDO-SIGILOSO".toByteArray()))))
        }
        assertEquals(500, erro.httpStatus)
        assertEquals("Categoria invalida", erro.faultString)
        assertTrue(erro.message!!.contains("Categoria invalida"))
        assertFalse(erro.message!!.contains(Base64.getEncoder().encodeToString("CONTEUDO-SIGILOSO".toByteArray())))
    }

    @Test
    fun `HTTP nao 2xx sem envelope vira excecao com o status`() {
        server.expect(requestTo(SoapConfig.WORKFLOW_ADDRESS))
            .andRespond(withStatus(HttpStatus.BAD_GATEWAY).contentType(MediaType.TEXT_HTML)
                .body("<html><body>502 Bad Gateway</body></html>"))
        val erro = assertThrows<SoftExpertSoapException> {
            client.newAssocDocument(NewAssocDocumentRequest("FXP-1", "dados", "DOC-7"))
        }
        assertEquals("SoftExpert newAssocDocument respondeu HTTP 502", erro.message)
    }

    @Test
    fun `HTTP 401 sem corpo vira excecao com o status e sem a senha`() {
        server.expect(requestTo(SoapConfig.WORKFLOW_ADDRESS))
            .andRespond(withStatus(HttpStatus.UNAUTHORIZED))
        val erro = assertThrows<SoftExpertSoapException> {
            client.newAssocDocument(NewAssocDocumentRequest("FXP-1", "dados", "DOC-7"))
        }
        assertEquals("SoftExpert newAssocDocument respondeu HTTP 401", erro.message)
        assertFalse(erro.message!!.contains("s3nh@!"))
    }

    @Test
    fun `resposta 200 com XXE e rejeitada`() {
        server.expect(requestTo(SoapConfig.WORKFLOW_ADDRESS))
            .andRespond(withSuccess("""<?xml version="1.0"?><!DOCTYPE e [<!ENTITY x SYSTEM "file:///etc/passwd">]>
                <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"><SOAP-ENV:Body>
                <ns1:newAssocDocumentResponse xmlns:ns1="urn:workflow"><Status>&x;</Status></ns1:newAssocDocumentResponse>
                </SOAP-ENV:Body></SOAP-ENV:Envelope>""", MediaType.TEXT_XML))
        val erro = assertThrows<SoftExpertSoapException> {
            client.newAssocDocument(NewAssocDocumentRequest("FXP-1", "dados", "DOC-7"))
        }
        assertTrue(erro.message!!.startsWith("SoftExpert newAssocDocument: XML invalido"))
    }

    @Test
    fun `host trocado por soft_expert_host, exceto windson`() {
        val outro = SoapConfig(SoftExpertEnvrioment("se-hmg.gruporovema.com.br", "u", "p", ""))
        assertEquals(URI("https://se-hmg.gruporovema.com.br/apigateway/se/ws/wf_ws.php"),
            outro.getUrl(SoapConfig.WORKFLOW_ADDRESS))
        assertEquals(URI(SoapConfig.DOCUMENT_ADDRESS), config.getUrl(SoapConfig.DOCUMENT_ADDRESS))
    }

    private fun resposta(namespace: String, operacao: String, corpo: String) =
        """<?xml version="1.0" encoding="UTF-8"?>
        <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/" xmlns:ns1="$namespace">
        <SOAP-ENV:Body><ns1:${operacao}Response>$corpo</ns1:${operacao}Response></SOAP-ENV:Body></SOAP-ENV:Envelope>"""
}
