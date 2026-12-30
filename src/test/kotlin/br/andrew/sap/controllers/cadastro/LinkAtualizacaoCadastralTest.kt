package br.andrew.sap.controllers.cadastro

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.services.cadastro.AtualizacaoCadastralService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.cadastro.SalesPersonsService
import br.andrew.sap.services.integracao.MailService
import br.andrew.sap.services.integracao.TelegramRequestService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.client.HttpClientErrorException
import org.thymeleaf.TemplateEngine
import org.thymeleaf.context.IContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Gerar o link publico de um cliente: quem pode, e o que a tela recebe. */
class LinkAtualizacaoCadastralTest {
    private val service = mock<BusinessPartnersService>().also {
        whenever(it.getById("'CLI0001'")).thenReturn(OData(linkedMapOf("CardCode" to "CLI0001", "CardName" to "FULANO", "SalesPersonCode" to 7,
            "BPBranchAssignment" to listOf(mapOf("BPLID" to 2, "DisabledForBP" to "tNO"), mapOf("BPLID" to 5, "DisabledForBP" to "tYES")))))
        whenever(it.getById("'CLI0009'")).thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "", HttpHeaders.EMPTY, byteArrayOf(), null))
    }
    private val vendedores = mock<SalesPersonsService>().also {
        whenever(it.getById(any<Int>())).thenReturn(OData(linkedMapOf("SalesEmployeeCode" to 7, "SalesEmployeeName" to "V", "Email" to "v@exemplo.com")))
    }
    private val correio = mock<MailService>()
    private val telegram = mock<TelegramRequestService>()
    private val modelo = mock<TemplateEngine>().also { whenever(it.process(any<String>(), any<IContext>())).thenReturn("corpo") }
    private val links = AtualizacaoCadastralService(correio, modelo, service, vendedores, telegram, "", "https://portal/cadastro")
    private val mvc = MockMvcBuilders.standaloneSetup(BusinessPartnersController(service, mock(), mock(), mock(), links, mock(), mock(), mock(), mock()))
        .setMessageConverters(JacksonMappers.springHttpConverter()).build()

    private fun usuario(papel: String, vendedor: Int? = null, filial: Int = 99, link: Boolean = true) =
        User("55", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(filial), listOfNotNull(papel, "atualizacao_cadastral".takeIf { link })).also { it.salesPersonCode = vendedor }
    private fun gerar(u: User, cliente: String = "CLI0001") = mvc.perform(post("/business-partners/key/$cliente/create").principal(u)).andReturn().response

    @Test
    fun `admin gera o link, e com o papel proprio tambem a cobranca, o vendedor da carteira e o vendedor_admin da carteira ou da filial`() {
        val podem = listOf(usuario("admin", link = false), usuario("atualizacao_cadastral"), usuario("cobranca"), usuario("vendedor", 7), usuario("vendedor_admin", 7), usuario("vendedor_admin", 8, filial = 2))
        podem.forEach { assertEquals(200, gerar(it).status, it.roles.toString()) }
        val chaves = argumentCaptor<String>()
        verify(service, times(podem.size)).atualizaKey(chaves.capture(), any())
        assertTrue(chaves.allValues.toSet().size == podem.size && chaves.allValues.all(AtualizacaoCadastralService::chaveValida))
    }

    @Test
    fun `os demais recebem 403 nas duas rotas e a chave do cliente nao muda`() {
        listOf(usuario("vendedor", 8), usuario("vendedor", null), usuario("vendedor", 8, filial = 2), usuario("vendedor_admin", 8),
            usuario("vendedor_admin", 8, filial = 5), usuario("cobranca", link = false), usuario("vendedor", 7, link = false),
            usuario("vendedor_admin", 7, filial = 2, link = false)).forEach { u ->
            val resposta = gerar(u)
            assertEquals(403, resposta.status, "${u.roles} ${u.salesPersonCode} ${u.bussinesPlace}")
            assertTrue("mensagem" in resposta.contentAsString, resposta.contentAsString)
            assertEquals(403, mvc.perform(get("/business-partners/key/CLI0001/create").principal(u)).andReturn().response.status)
        }
        verify(service, never()).atualizaKey(any(), any())
    }

    @Test
    fun `cliente que nao existe e 404`() = assertEquals(404, gerar(usuario("admin"), "CLI0009").status)

    @Test
    fun `a tela recebe o link gravado antes de os avisos sairem`() {
        val fila = mutableListOf<Runnable>()
        links.emSegundoPlano = { fila += it }
        val resposta = JacksonMappers.kotlin().readTree(gerar(usuario("admin")).contentAsString)
        val chaves = argumentCaptor<String>()
        verify(service).atualizaKey(chaves.capture(), any<BusinessPartner>())
        val link = "https://portal/cadastro/${chaves.firstValue}"
        assertEquals(listOf("CLI0001", "FULANO", link, "true"), listOf("cardCode", "cardName", "link", "avisado").map { resposta[it].asString() })
        verify(correio, never()).sendEmail(any(), any())
        verify(telegram, never()).send(any(), any())
        verifyNoInteractions(vendedores)

        fila.single().run()
        verify(correio).sendEmail(any(), any())
        val texto = argumentCaptor<String>()
        verify(telegram).send(texto.capture(), any())
        assertTrue(link in texto.firstValue)
    }

    @Test
    @Timeout(10)
    fun `aviso parado ou com falha nao segura nem esconde o link`() {
        val parada = CountDownLatch(1)
        val saiu = CountDownLatch(1)
        whenever(correio.sendEmail(any(), any())).thenAnswer { parada.await() }
        whenever(telegram.send(any(), any())).thenAnswer { saiu.countDown(); throw IllegalStateException("fora do ar") }
        val resposta = gerar(usuario("admin"))
        assertEquals(200, resposta.status)
        assertTrue("https://portal/cadastro/" in resposta.contentAsString)
        parada.countDown()
        assertTrue(saiu.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `sem e-mail e sem Telegram ligados a tela sabe que ninguem foi avisado`() {
        links.emSegundoPlano = {}
        fun avisado(semEmail: Boolean, comTelegram: Boolean): Boolean {
            whenever(correio.disable).thenReturn(semEmail)
            whenever(telegram.ligado()).thenReturn(comTelegram)
            return JacksonMappers.kotlin().readTree(gerar(usuario("admin")).contentAsString)["avisado"].asBoolean()
        }
        assertEquals(listOf(false, true, true, true), listOf(avisado(true, false), avisado(true, true), avisado(false, false), avisado(false, true)))
    }
}
