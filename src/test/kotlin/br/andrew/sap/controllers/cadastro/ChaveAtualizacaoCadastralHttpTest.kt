package br.andrew.sap.controllers.cadastro

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.OrderBy
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.sap.partner.ReferenciaComercial
import br.andrew.sap.services.cadastro.AtualizacaoCadastralService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.cadastro.ReferenciaComercialService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/** A chave do link publico de atualizacao cadastral nao sai para o cliente e so altera o cadastro de quem e dono dela. */
class ChaveAtualizacaoCadastralHttpTest {

    private fun cadastro(codigo: String) = linkedMapOf<String, Any?>("CardCode" to codigo, "CardName" to "FULANO", "Phone1" to "69", "U_keyUpdate" to CHAVE)

    private val service = mock<BusinessPartnersService>().also {
        whenever(it.getById("'CLI0001'")).thenReturn(OData(cadastro("CLI0001")))
        whenever(it.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to listOf(cadastro("CLI0001")))))
        whenever(it.get(any<Filter>(), any<OrderBy>(), any())).thenReturn(OData(linkedMapOf("value" to listOf(cadastro("CLI0001"), cadastro("CLI0002")))))
    }
    private val referencias = mock<ReferenciaComercialService>().also {
        whenever(it.getByCardCode("CLI0001")).thenReturn(ReferenciaComercial("CLI0001"))
    }
    private val mvc = MockMvcBuilders.standaloneSetup(
        BusinessPartnersController(service, mock(), mock(), referencias, mock(), mock(), mock(), mock(), mock()))
        .setMessageConverters(JacksonMappers.springHttpConverter()).build()

    private fun gravar(corpo: String) = mvc.perform(post("/business-partners/key/$CHAVE").contentType(MediaType.APPLICATION_JSON)
        .content(corpo).characterEncoding(Charsets.UTF_8)).andReturn().response

    private fun gravado(): BusinessPartner {
        val parceiro = argumentCaptor<BusinessPartner>()
        verify(service).update(parceiro.capture(), eq("'CLI0001'"))
        return parceiro.firstValue
    }

    @Test
    fun `nenhuma consulta de cliente devolve a chave`() {
        listOf("/business-partners", "/business-partners/CLI0001", "/business-partners/key/$CHAVE").forEach { rota ->
            val resposta = mvc.perform(get(rota)).andReturn().response
            assertEquals(200, resposta.status, rota)
            assertTrue("CLI0001" in resposta.contentAsString && "FULANO" in resposta.contentAsString, "$rota: ${resposta.contentAsString}")
            assertFalse("keyupdate" in resposta.contentAsString.lowercase() || CHAVE in resposta.contentAsString, "$rota: ${resposta.contentAsString}")
        }
    }

    @Test
    fun `a chave continua sendo lida do SAP e nao vai em nenhum JSON`() {
        val lido = OData(cadastro("CLI0001")).tryGetValue<BusinessPartner>()
        assertEquals(CHAVE, lido.U_keyUpdate)
        listOf(OData().mapper, JacksonMappers.kotlin(), JacksonMappers.springDefaults(JacksonMappers.jackson2Builder()).build()).forEach {
            assertFalse(CHAVE in it.writeValueAsString(lido))
            assertEquals(CHAVE, it.readValue("""{"U_keyUpdate":"$CHAVE"}""", BusinessPartner::class.java).U_keyUpdate)
        }
    }

    @Test
    fun `o dono da chave atualiza o proprio cadastro e as proprias referencias`() {
        val resposta = gravar("""{"CardCode":"CLI0001","Phone1":"6999","BPAddresses":[{"AddressName":"A","BPCode":"CLI0001"}],
            "ContactEmployees":[{"Name":"X","CardCode":"CLI0001"}],"Referencias":{"Code":"CLI0001","U_cardCode":"CLI0001"}}""")
        assertEquals(200, resposta.status, resposta.contentAsString)
        assertEquals("6999", gravado().phone1)
        verify(referencias).update(any<ReferenciaComercial>(), eq("'CLI0001'"))
    }

    @Test
    fun `o link vale uma vez, e so e gasto quando o cadastro foi gravado`() {
        var chave = CHAVE
        whenever(service.get(any<Filter>())).thenAnswer { OData(linkedMapOf("value" to listOf(cadastro("CLI0001") + ("U_keyUpdate" to chave)))) }
        whenever(service.limpaKey("CLI0001")).thenAnswer { chave = ""; null }
        assertEquals(403, gravar("""{"CardCode":"CLI0002"}""").status)
        whenever(service.update(any<BusinessPartner>(), any())).thenThrow(IllegalStateException("SAP recusou"))
        org.junit.jupiter.api.assertThrows<Exception> { gravar("""{"Phone1":"6999"}""") }
        verify(service, never()).limpaKey(any())

        org.mockito.Mockito.doReturn(null).`when`(service).update(any<BusinessPartner>(), any())
        assertEquals(200, gravar("""{"Phone1":"6999"}""").status)
        respostas(CHAVE).forEach { (status, texto) ->
            assertEquals(404, status)
            assertTrue("Parceiro não encontrado ou link inválido" in texto, texto)
        }
    }

    @Test
    fun `enviar anexos nao gasta o link`() {
        val anexar = { mvc.perform(multipart("/business-partners/key/{chave}/attachment", CHAVE)
            .file(MockMultipartFile("file", "a.txt", "text/plain", byteArrayOf(1)))).andReturn().response.status }
        assertEquals(listOf(200, 200), listOf(anexar(), anexar()))
        verify(service, never()).limpaKey(any())
        assertEquals(200, gravar("""{"Phone1":"6999"}""").status)
        verify(service).limpaKey("CLI0001")
    }

    @Test
    fun `sem codigo no corpo vale o dono da chave`() {
        assertEquals(200, gravar("""{"Phone1":"6999"}""").status)
        gravado().let { assertEquals("CLI0001", it.cardCode); assertEquals("6999", it.phone1); assertNull(it.referencias) }
        verify(referencias, never()).update(any<ReferenciaComercial>(), any())
    }

    @Test
    fun `codigo de outro cliente em qualquer parte do corpo recusa com 403 e nada e gravado`() {
        listOf("""{"CardCode":"CLI0002","Phone1":"6999"}""", """{"CardCode":"cli0001"}""",
            """{"CardCode":"CLI0001","BPAddresses":[{"AddressName":"A","BPCode":"CLI0002"}]}""",
            """{"CardCode":"CLI0001","ContactEmployees":[{"Name":"X","CardCode":"CLI0002"}]}""",
            """{"CardCode":"CLI0001","Referencias":{"Code":"CLI0001","U_cardCode":"CLI0002"}}""",
            """{"CardCode":"CLI0001","Referencias":{"Code":"CLI0002"}}""",
        ).forEach { corpo ->
            val resposta = gravar(corpo)
            assertEquals(403, resposta.status, corpo)
            assertTrue("Este link não permite alterar o cadastro de outro cliente." in resposta.getContentAsString(Charsets.UTF_8), resposta.contentAsString)
        }
        verify(service, never()).update(any<BusinessPartner>(), any())
        verify(referencias, never()).update(any<ReferenciaComercial>(), any())
        verify(referencias, never()).save(any<ReferenciaComercial>())
    }

    /** O que o SAP receberia, como JSON. */
    private fun json(valor: Any) = JacksonMappers.kotlin().readTree(OData().mapper.writeValueAsString(valor))

    private val cadastroCompleto = """{"CardCode":"CLI0001","CardName":"FULANO","Phone1":"69","Series":71,"SalesPersonCode":60,"CreditLine":1000.0,
        "U_keyUpdate":"$CHAVE","U_fazer_fluxo_prazo":"1","BPAddresses":[{"AddressName":"FAZENDA","AddressType":"bo_ShipTo","RowNum":0,"BPCode":"CLI0001",
        "Street":"RUA A","City":"VILHENA","County":"5","State":"RO","Country":"BR","TypeOfAddress":"Rodovia","U_Localidade":12}],
        "ContactEmployees":[{"Name":"SOCIO","InternalCode":7,"CardCode":"CLI0001","U_tipoPessoa":"socio"},
        {"Name":"MARIA","InternalCode":8,"CardCode":"CLI0001","U_tipoPessoa":"conjuge"}]}"""

    private fun noSap() = whenever(service.get(any<Filter>())).thenAnswer {
        OData(linkedMapOf("value" to listOf(JacksonMappers.kotlin().readValue(cadastroCompleto, LinkedHashMap::class.java))))
    }

    @Test
    fun `so os campos do formulario chegam ao SAP, mesmo com todos os outros no corpo`() {
        noSap()
        assertEquals(200, gravar("""{"CardCode":"CLI0001","CardName":"OUTRO","CardType":"cSupplier","Phone1":"1","Phone2":"2","EmailAddress":"a@b.c",
            "U_Rov_Data_Nascimento":"1980-01-01","U_Rov_Nome_Mae":"ANA","CreditLine":999999,"SalesPersonCode":1,"SlpCode":1,"SalesEmployeeName":"X",
            "CurrentAccountBalance":1,"Series":1,"FreeText":"x","U_fazer_fluxo_prazo":"1","U_id_forca":"1","AttachmentEntry":1,"TaxId0":"1","TaxId4":"1",
            "U_sysfeed_status":"x","U_dataSerasa":"2026-01-01","CreateDate":"x","U_keyUpdate":"x","RemoveContacts":[7],"PriceListNum":1,
            "BPBranchAssignment":[{"BPLID":1}],"BPPaymentMethods":[{"PaymentMethodCode":"X"}],"BPFiscalTaxIDCollection":[{"TaxId0":"1"}]}""").status)
        val enviado = json(gravado())
        assertEquals(mapOf("CardCode" to "CLI0001", "Phone1" to "1", "Phone2" to "2", "EmailAddress" to "a@b.c",
            "U_Rov_Data_Nascimento" to "1980-01-01", "U_Rov_Nome_Mae" to "ANA"), JacksonMappers.kotlin().convertValue(enviado, Map::class.java))
    }

    @Test
    fun `endereco existente muda so o que a tela edita e o novo entra sem localidade`() {
        noSap()
        assertEquals(200, gravar("""{"BPAddresses":[
            {"AddressName":"TROCADO","AddressType":"bo_ShipTo","RowNum":0,"Street":"RUA B","County":"9","State":"MT","City":"X","Country":"US","TypeOfAddress":"X","U_Localidade":99},
            {"AddressName":"NOVO","AddressType":"bo_BillTo","RowNum":1,"BPCode":"CLI0001","Street":"RUA C","U_Localidade":99}]}""").status)
        val (existente, novo) = gravado().getAddresses()
        assertEquals(listOf("FAZENDA", "RUA B", "9", "MT", "VILHENA", "BR", "Rodovia", 12, 0, "CLI0001"), existente.run {
            listOf(addressName, Street, County, State, City, Country, typeOfAddress, U_Localidade, RowNum, getBPCode()) })
        assertEquals(listOf("NOVO", "RUA C", null, 1, "CLI0001"), novo.run { listOf(addressName, Street, U_Localidade, RowNum, getBPCode()) })
    }

    @Test
    fun `dos contatos so o conjuge muda, e o codigo de contato alheio nao e aceito`() {
        noSap()
        assertEquals(200, gravar("""{"ContactEmployees":[{"Name":"SOCIO 2","InternalCode":7,"U_tipoPessoa":"conjuge"},
            {"Name":"MARIA B","InternalCode":8,"U_tipoPessoa":"socio","FirstName":"X","U_TX_IdFiscalAut":"111"},
            {"Name":"ALHEIO","InternalCode":900,"U_tipoPessoa":"conjuge"},{"Name":"GERENTE","U_tipoPessoa":"gerente"},
            {"Name":"NOVA","U_tipoPessoa":"conjuge"}]}""").status)
        assertEquals(listOf("MARIA B/8/conjuge/111/null", "NOVA/null/conjuge/null/null"),
            gravado().ContactEmployees.map { "${it.Name}/${it.InternalCode}/${it.U_tipoPessoa}/${it.U_TX_IdFiscalAut}/${it.FirstName}" })
    }

    @Test
    fun `das referencias so nome e telefone, sempre nas do dono da chave`() {
        assertEquals(200, gravar("""{"Referencias":{"Code":"CLI0001","REFERENCIACollection":[
            {"Code":"CLI0002","LineId":1,"U_nome":"LOJA","U_telefone":"69","U_anotacao":"interna"}]}}""").status)
        val ref = argumentCaptor<ReferenciaComercial>()
        verify(referencias).update(ref.capture(), eq("'CLI0001'"))
        assertEquals(mapOf("Code" to "CLI0001", "LineId" to 1, "U_nome" to "LOJA", "U_telefone" to "69"),
            JacksonMappers.kotlin().convertValue(json(ref.firstValue.getReferencias()!!.single()), Map::class.java))
    }

    /** Status e texto de cada rota publica para a mesma chave. */
    private fun respostas(chave: String) = listOf(get("/business-partners/key/{chave}", chave),
        post("/business-partners/key/{chave}", chave).contentType(MediaType.APPLICATION_JSON).content("{}"),
        multipart("/business-partners/key/{chave}/attachment", chave).file(MockMultipartFile("file", "a.txt", "text/plain", byteArrayOf(1))))
        .map { mvc.perform(it).andReturn().response.run { status to getContentAsString(Charsets.UTF_8) } }

    @Test
    fun `chave fora do formato e recusada sem consultar o SAP`() {
        listOf("x' or CardCode eq 'CLI0001", "$CHAVE'", "'", CHAVE.uppercase(), CHAVE.drop(1), CHAVE + "0", "$CHAVE\n", "abc123chave").forEach { chave ->
            respostas(chave).forEach { (status, texto) ->
                assertEquals(404, status, chave)
                assertTrue("Parceiro não encontrado ou link inválido" in texto, texto)
            }
        }
        verifyNoInteractions(service, referencias)
    }

    @Test
    fun `fora do formato, sem dono ou de outra chave - a resposta e a mesma`() {
        val foraDoFormato = respostas("'")
        whenever(service.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to listOf<Any>())))
        val semDono = respostas(CHAVE)
        whenever(service.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to listOf(cadastro("CLI0001") + ("U_keyUpdate" to "f".repeat(64))))))
        val deOutraChave = respostas(CHAVE)
        assertEquals(1, (foraDoFormato + semDono + deOutraChave).toSet().size, "$foraDoFormato $semDono $deOutraChave")
        verify(service, never()).update(any<BusinessPartner>(), any())
    }

    @Test
    fun `a chave nova tem o formato aceito e nao se repete`() {
        val chaves = List(50) { AtualizacaoCadastralService.novaChave() }
        assertTrue(chaves.all(AtualizacaoCadastralService::chaveValida), chaves.toString())
        assertEquals(50, chaves.toSet().size)
    }

    private companion object { val CHAVE = "0123456789abcdef".repeat(4) }
}
