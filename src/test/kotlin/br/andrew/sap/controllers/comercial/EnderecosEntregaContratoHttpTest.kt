package br.andrew.sap.controllers.comercial

import br.andrew.sap.controllers.handler.ControllerAdviceExceptionHandler
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EnderecosEntregaContratoService
import br.andrew.sap.services.comercial.leiturasDeTeste
import br.andrew.sap.services.integracao.TelegramRequestService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** GET /contrato-venda-futura/{id}/enderecos-entrega. Contrato da filial 2, vendedor 45, localidade 36. */
@Timeout(30)
class EnderecosEntregaContratoHttpTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val clientes = mock<BusinessPartnersService>()
    private val telegram = mock<TelegramRequestService>()
    private val leituras = leiturasDeTeste()
    private val rotas = MockMvcBuilders.standaloneSetup(EnderecosEntregaContratoController(EnderecosEntregaContratoService(clientes), contratos, leituras))
        .setControllerAdvice(ConsultaEmAndamentoHandler(), VendaFuturaStatusHandler(), ControllerAdviceExceptionHandler(mock(), telegram, mock()))
        .setMessageConverters(StringHttpMessageConverter(Charsets.UTF_8), JacksonMappers.springHttpConverter()).build()

    private fun endereco(nome: String, tipo: String, localidade: Int?) =
        """{"AddressName":"$nome","AddressType":"$tipo","Street":"RUA $nome","StreetNo":"10","ZipCode":"76900-000","Block":"CENTRO","U_Localidade":$localidade}"""
    private fun cadastro(vararg enderecos: String) = OData(linkedMapOf("value" to
        """{"CardCode":"C1","CardName":"JOSE","Phone1":"69999","CreditLine":5000.0,"TaxId4":"123.456.789-09","BPAddresses":[${enderecos.joinToString(",")}]}"""))
    private fun contrato(localidade: Int?) = OData(linkedMapOf("value" to OData().mapper.writeValueAsString(
        Contrato(10, "C1", mutableListOf<Item>(), 45, "Cliente", 2).also { it.DocEntry = 1; it.U_Localidade = localidade })))

    init {
        whenever(contratos.getById(1)).thenReturn(contrato(36))
        whenever(clientes.getById("'C1'")).thenReturn(cadastro(endereco("COB", "bo_BillTo", 36), endereco("UM", "bo_ShipTo", 7), endereco("DOIS", "bo_ShipTo", 36)))
    }

    private fun usuario(vararg papeis: String, filial: Int = 2, vendedor: Int? = null) =
        User("9", "V", UserOriginEnum.EmployeesInfo, "v", "", "", listOf(filial), papeis.toList()).also { it.salesPersonCode = vendedor }
    private val dono = usuario("vendedor", vendedor = 45)
    private fun pedir(quem: Authentication) = rotas.perform(get("/contrato-venda-futura/1/enderecos-entrega").principal(quem)).andReturn().response
    private fun lista(quem: Authentication = dono) = pedir(quem).let {
        assertEquals(200, it.status, it.contentAsString); JacksonMappers.kotlin().readTree(it.contentAsString)
    }

    @Test fun `so os de entrega, com os nomes do SAP e o padrao da localidade do contrato`() {
        assertEquals(JacksonMappers.kotlin().readTree("""[
            {"AddressName":"UM","AddressType":"bo_ShipTo","Street":"RUA UM","StreetNo":"10","ZipCode":"76900-000","U_Localidade":7,"padrao":false},
            {"AddressName":"DOIS","AddressType":"bo_ShipTo","Street":"RUA DOIS","StreetNo":"10","ZipCode":"76900-000","U_Localidade":36,"padrao":true}]"""), lista())
        verify(contratos, times(1)).getById(1)
    }

    @Test fun `sem localidade no contrato ou no cliente, o padrao e o primeiro`() {
        listOf(null, 99).forEach { localidade ->
            whenever(contratos.getById(1)).thenReturn(contrato(localidade))
            assertEquals(listOf(true, false), lista().toList().map { it.get("padrao").asBoolean() }, "$localidade")
        }
    }

    @Test fun `cliente sem endereco de entrega e lista vazia, falha na leitura e erro`() {
        whenever(clientes.getById("'C1'")).thenReturn(cadastro(endereco("COB", "bo_BillTo", 36)))
        assertEquals(0, lista().size())
        whenever(clientes.getById("'C1'")).thenThrow(RuntimeException("sem SL"))
        assertTrue(pedir(dono).status >= 500)
    }

    @Test fun `ve quem pode retirar`() = listOf(dono, usuario("vendedor", filial = 3, vendedor = 45), usuario("vendedor_admin"), usuario("admin", filial = 9))
        .forEach { assertEquals(2, lista(it).size(), "${it.roles}") }

    @Test fun `os outros recebem 403 sem ler o cliente e sem alerta no Telegram`() {
        listOf(usuario("vendedor", vendedor = 46), usuario("vendedor_admin", filial = 3), usuario("cobranca"), usuario("vf_adiantamento"),
            usuario("vf_devolucao_entrega"), TestingAuthenticationToken("x", "x")).forEach {
            val r = pedir(it)
            assertEquals(403, r.status, "${it.authorities}")
            assertTrue("permissão" in r.getContentAsString(Charsets.UTF_8))
        }
        verify(clientes, never()).getById(any<String>())
        verifyNoInteractions(telegram)
    }

    @Test fun `leitura lenta e 409, a repeticao recebe a mesma e quem nao pode segue barrado`() {
        val sap = CountDownLatch(1)
        whenever(clientes.getById("'C1'")).thenAnswer { sap.await(); cadastro(endereco("UM", "bo_ShipTo", 36)) }
        leituras.prazo = Duration.ofMillis(500)
        val lenta = pedir(dono)
        assertEquals(409, lenta.status); assertTrue("EM_ANDAMENTO" in lenta.contentAsString)
        sap.countDown(); leituras.prazo = Duration.ofSeconds(10)
        assertEquals(403, pedir(usuario("vendedor", vendedor = 46)).status)
        assertEquals(1, lista().size())
        verify(clientes, times(1)).getById("'C1'")
        assertFalse("123.456.789-09" in pedir(dono).contentAsString)
    }
}
