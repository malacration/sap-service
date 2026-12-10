package br.andrew.sap.services.softexpert.soap

import br.andrew.sap.services.softexpert.soap.SoftExpertSoapXml.Parsed
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

class SoftExpertSoapXmlTest {

    private val hostil = "A<b>&\"'</b>]]>"

    // ------------------------------------------------------------ envelopes

    @Test
    fun `newWorkflowEditData escapa valores e segue nomes e ordem do WSDL`() {
        val xml = SoftExpertSoapXml.newWorkflowEditData(
            NewWorkflowEditDataRequest(
                processId = "assinatura-pedido",
                workflowTitle = "Pedido $hostil",
                entities = listOf(
                    WorkflowEntity("dados", listOf(
                        WorkflowEntityAttribute("cliente", hostil),
                        WorkflowEntityAttribute("total", "51.00"),
                    ))
                ),
            )
        )
        val texto = String(xml, Charsets.UTF_8)
        assertFalse(texto.contains("<b>"), "valor nao pode virar marcacao")
        assertTrue(texto.contains("&lt;b&gt;&amp;"))

        val op = operacao(xml, "urn:workflow", "newWorkflowEditData")
        assertEquals(listOf("ProcessID", "WorkflowTitle", "EntityList"), nomes(op))
        assertEquals("assinatura-pedido", op.filho("ProcessID").textContent)
        assertEquals("Pedido $hostil", op.filho("WorkflowTitle").textContent)

        val entity = op.filho("EntityList").filho("Entity")
        assertEquals(listOf("EntityID", "EntityAttributeList"), nomes(entity))
        assertEquals("dados", entity.filho("EntityID").textContent)
        val atributos = entity.filho("EntityAttributeList").filhos()
        assertEquals(listOf("EntityAttribute", "EntityAttribute"), atributos.map { it.localName })
        assertEquals(listOf("EntityAttributeID", "EntityAttributeValue"), nomes(atributos[0]))
        assertEquals("cliente", atributos[0].filho("EntityAttributeID").textContent)
        assertEquals(hostil, atributos[0].filho("EntityAttributeValue").textContent)
        assertEquals("51.00", atributos[1].filho("EntityAttributeValue").textContent)
    }

    @Test
    fun `newWorkflowEditData sem entidades omite EntityList`() {
        val op = operacao(SoftExpertSoapXml.newWorkflowEditData(
            NewWorkflowEditDataRequest("p", "t", entities = null)), "urn:workflow", "newWorkflowEditData")
        assertEquals(listOf("ProcessID", "WorkflowTitle"), nomes(op))
    }

    @Test
    fun `newAssocDocument segue nomes e ordem do WSDL`() {
        val op = operacao(SoftExpertSoapXml.newAssocDocument(
            NewAssocDocumentRequest(workflowId = "FXP-1", activityId = "dados", documentId = "DOC&1")),
            "urn:workflow", "newAssocDocument")
        assertEquals(listOf("WorkflowID", "ActivityID", "DocumentID"), nomes(op))
        assertEquals("FXP-1", op.filho("WorkflowID").textContent)
        assertEquals("dados", op.filho("ActivityID").textContent)
        assertEquals("DOC&1", op.filho("DocumentID").textContent)
    }

    @Test
    fun `newDocument2 envia arquivo em base64 e campos na ordem do WSDL`() {
        val conteudo = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x00, 0x3C, 0x26, -1)
        val xml = SoftExpertSoapXml.newDocument2(NewDocument2Request(
            categoryId = "PEDIDO-VENDA2",
            title = "Pedido $hostil",
            summary = "",
            date = "2026-12-03",
            files = listOf(SoftExpertFile("Pedido <1>.pdf", conteudo)),
        ))
        val op = operacao(xml, "urn:document", "newDocument2")
        assertEquals(
            listOf("CategoryID", "DocumentID", "Title", "Summary", "Date", "Attributes", "ResponsibleUserID",
                "RevisionMembers", "TemplateID", "Files", "Keywords", "LanguageID", "RevisionID"),
            nomes(op)
        )
        assertEquals("PEDIDO-VENDA2", op.filho("CategoryID").textContent)
        assertEquals("Pedido $hostil", op.filho("Title").textContent)
        assertEquals("2026-12-03", op.filho("Date").textContent)
        assertTrue(op.filho("Attributes").filhos().isEmpty())
        assertTrue(op.filho("Keywords").filhos().isEmpty())

        val item = op.filho("Files").filho("item")
        assertEquals(listOf("Name", "Content", "Container"), nomes(item))
        assertEquals("Pedido <1>.pdf", item.filho("Name").textContent)
        assertEquals(Base64.getEncoder().encodeToString(conteudo), item.filho("Content").textContent)
        assertTrue(conteudo.contentEquals(Base64.getDecoder().decode(item.filho("Content").textContent)))
        assertEquals("", item.filho("Container").textContent)
    }

    @Test
    fun `caracteres proibidos em XML 1_0 sao removidos e o envelope continua valido`() {
        val xml = SoftExpertSoapXml.newAssocDocument(
            NewAssocDocumentRequest("W\u0000F\u0001", "a\tb\nc", "😀ok￾"))
        val op = operacao(xml, "urn:workflow", "newAssocDocument")
        assertEquals("WF", op.filho("WorkflowID").textContent)
        assertEquals("a\tb\nc", op.filho("ActivityID").textContent)
        assertEquals("😀ok", op.filho("DocumentID").textContent)
    }

    @Test
    fun `toString do arquivo nao expoe o conteudo`() {
        val file = SoftExpertFile("a.pdf", "segredo".toByteArray())
        assertFalse(file.toString().contains("segredo"))
        assertFalse(NewDocument2Request("c", "t", "", "d", listOf(file)).toString().contains("segredo"))
    }

    // ------------------------------------------------------------ respostas

    @Test
    fun `resposta SUCCESS de newWorkflowEditData`() {
        val parsed = SoftExpertSoapXml.parse(resposta("urn:workflow", "newWorkflowEditData",
            "<Status>SUCCESS</Status><Code>1</Code><Detail>ok</Detail><RecordKey>12</RecordKey><RecordID>FXP-N000430</RecordID>"),
            "urn:workflow", "newWorkflowEditData")
        val op = assertInstanceOf(Parsed.Operation::class.java, parsed)
        assertEquals("SUCCESS", op.text("Status"))
        assertEquals("FXP-N000430", op.text("RecordID"))
        assertEquals("12", op.text("RecordKey"))
    }

    @Test
    fun `resposta FAILURE com detail`() {
        val op = SoftExpertSoapXml.parse(resposta("urn:document", "newDocument2",
            "<Status>FAILURE</Status><Code>56</Code><Detail>Categoria &lt;X&gt; inexistente</Detail><RecordID/>"),
            "urn:document", "newDocument2") as Parsed.Operation
        assertEquals("FAILURE", op.text("Status"))
        assertEquals("56", op.text("Code"))
        assertEquals("Categoria <X> inexistente", op.text("Detail"))
        assertEquals("", op.text("RecordID"), "elemento vazio vira string vazia, como no Axis")
        assertNull(op.text("RecordKey"), "elemento ausente vira null")
    }

    @Test
    fun `valores da resposta sao preservados exatamente, sem trim`() {
        val op = SoftExpertSoapXml.parse(resposta("urn:workflow", "newWorkflowEditData",
            "<Status> SUCCESS </Status><Code>1</Code><Detail>\n  ok\t</Detail><RecordKey>  </RecordKey><RecordID> FXP-1 </RecordID>"),
            "urn:workflow", "newWorkflowEditData") as Parsed.Operation
        assertEquals(" SUCCESS ", op.text("Status"))
        assertEquals(" FXP-1 ", op.text("RecordID"))
        assertEquals("  ", op.text("RecordKey"))
        assertEquals("\n  ok\t", op.text("Detail"))
    }

    @Test
    fun `xsi nil vira null`() {
        val xml = """<SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"
            xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><SOAP-ENV:Body>
            <ns1:newDocument2Response xmlns:ns1="urn:document"><Status>FAILURE</Status>
            <RecordID xsi:nil="true"/></ns1:newDocument2Response></SOAP-ENV:Body></SOAP-ENV:Envelope>""".toByteArray()
        val op = SoftExpertSoapXml.parse(xml, "urn:document", "newDocument2") as Parsed.Operation
        assertNull(op.text("RecordID"))
        assertEquals("FAILURE", op.text("Status"))
    }

    @Test
    fun `CR e CRLF em titulos e valores sobrevivem ao parse do servidor`() {
        val titulo = "Linha 1\r\nLinha 2\rFim\n"
        val valor = "Rua A,\r\nLote 1\t<&>"
        val xml = SoftExpertSoapXml.newWorkflowEditData(NewWorkflowEditDataRequest("p", titulo,
            listOf(WorkflowEntity("dados", listOf(WorkflowEntityAttribute("endereco", valor))))))
        assertFalse(xml.contains('\r'.code.toByte()), "nenhum CR literal no envelope")
        assertTrue(String(xml, Charsets.UTF_8).contains("Linha 1&#xD;\nLinha 2&#xD;Fim"))

        val op = operacao(xml, "urn:workflow", "newWorkflowEditData")
        assertEquals(titulo, op.filho("WorkflowTitle").textContent)
        assertEquals(valor, op.filho("EntityList").filho("Entity").filho("EntityAttributeList")
            .filho("EntityAttribute").filho("EntityAttributeValue").textContent)

        val doc = operacao(SoftExpertSoapXml.newDocument2(NewDocument2Request("c", titulo, "Resumo\r\n", "d",
            listOf(SoftExpertFile("a\r.pdf", byteArrayOf(1))))), "urn:document", "newDocument2")
        assertEquals(titulo, doc.filho("Title").textContent)
        assertEquals("Resumo\r\n", doc.filho("Summary").textContent)
        assertEquals("a\r.pdf", doc.filho("Files").filho("item").filho("Name").textContent)
    }

    @Test
    fun `filhos nao qualificados tambem sao lidos`() {
        val detalhe = "Associa\u00e7\u00e3o feita"
        val xml = """<?xml version="1.0" encoding="ISO-8859-1"?>
            <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/">
            <SOAP-ENV:Body><ns1:newAssocDocumentResponse xmlns:ns1="urn:workflow">
            <Status>SUCCESS</Status><Code>1</Code><Detail>$detalhe</Detail>
            </ns1:newAssocDocumentResponse></SOAP-ENV:Body></SOAP-ENV:Envelope>""".toByteArray(Charsets.ISO_8859_1)
        val op = SoftExpertSoapXml.parse(xml, "urn:workflow", "newAssocDocument") as Parsed.Operation
        assertEquals("SUCCESS", op.text("Status"))
        assertEquals(detalhe, op.text("Detail"))
    }

    @Test
    fun `SOAP Fault`() {
        val xml = """<SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"><SOAP-ENV:Body>
            <SOAP-ENV:Fault><faultcode>SOAP-ENV:Client</faultcode><faultstring>Usuario invalido</faultstring></SOAP-ENV:Fault>
            </SOAP-ENV:Body></SOAP-ENV:Envelope>""".toByteArray()
        val fault = assertInstanceOf(Parsed.Fault::class.java,
            SoftExpertSoapXml.parse(xml, "urn:workflow", "newAssocDocument"))
        assertEquals("SOAP-ENV:Client", fault.code)
        assertEquals("Usuario invalido", fault.message)
    }

    @Test
    fun `DOCTYPE com entidade externa e rejeitado sem ler o arquivo`(@TempDir dir: Path) {
        val segredo = dir.resolve("segredo.txt").also { Files.writeString(it, "SEGREDO-XXE") }
        val xml = """<?xml version="1.0"?>
            <!DOCTYPE e [<!ENTITY xxe SYSTEM "${segredo.toUri()}">]>
            <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"><SOAP-ENV:Body>
            <ns1:newAssocDocumentResponse xmlns:ns1="urn:workflow"><Status>&xxe;</Status></ns1:newAssocDocumentResponse>
            </SOAP-ENV:Body></SOAP-ENV:Envelope>""".toByteArray()
        val erro = assertThrows<SoftExpertSoapException> {
            SoftExpertSoapXml.parse(xml, "urn:workflow", "newAssocDocument")
        }
        assertFalse(erro.message!!.contains("SEGREDO"))
    }

    @Test
    fun `DOCTYPE interno (billion laughs) e rejeitado`() {
        val xml = """<?xml version="1.0"?><!DOCTYPE l [<!ENTITY a "aaaa"><!ENTITY b "&a;&a;&a;&a;">]>
            <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"><SOAP-ENV:Body/>
            </SOAP-ENV:Envelope>""".toByteArray()
        assertThrows<SoftExpertSoapException> { SoftExpertSoapXml.parse(xml, "urn:workflow", "newAssocDocument") }
    }

    @Test
    fun `XML invalido, sem envelope, operacao ou namespace inesperados sao rejeitados`() {
        val casos = listOf(
            "<html><body>Bad gateway</body></html>",
            "nao e xml",
            resposta("urn:workflow", "getWorkflow", "<Status>SUCCESS</Status>"),
            resposta("urn:document", "newAssocDocument", "<Status>SUCCESS</Status>"),
        )
        casos.forEach { xml ->
            assertThrows<SoftExpertSoapException>(xml) {
                SoftExpertSoapXml.parse(xml.toByteArray(), "urn:workflow", "newAssocDocument")
            }
        }
    }

    // ------------------------------------------------------------ helpers

    private fun resposta(ns: String, operacao: String, corpo: String) =
        """<?xml version="1.0" encoding="UTF-8"?>
        <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/" xmlns:ns1="$ns">
        <SOAP-ENV:Body><ns1:${operacao}Response>${corpo.replace("<", "<ns1:").replace("<ns1:/", "</ns1:")}</ns1:${operacao}Response>
        </SOAP-ENV:Body></SOAP-ENV:Envelope>"""

    private fun SoftExpertSoapXml.parse(xml: String, ns: String, op: String) = parse(xml.toByteArray(), ns, op)

    private fun operacao(xml: ByteArray, ns: String, nome: String): Element {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(ByteArrayInputStream(xml))
        val envelope = doc.documentElement
        assertEquals("Envelope", envelope.localName)
        assertEquals(SoftExpertSoapXml.SOAP_ENV_NS, envelope.namespaceURI)
        val body = envelope.filhos().single()
        assertEquals("Body", body.localName)
        val op = body.filhos().single()
        assertEquals(nome, op.localName)
        assertEquals(ns, op.namespaceURI)
        assertTrue(op.todosDescendentes().all { it.namespaceURI == ns }, "filhos qualificados em $ns")
        return op
    }

    private fun Element.filhos(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private fun Element.filho(nome: String): Element = filhos().single { it.localName == nome }
    private fun nomes(e: Element) = e.filhos().map { it.localName }
    private fun Element.todosDescendentes(): List<Element> = filhos().flatMap { listOf(it) + it.todosDescendentes() }
}
