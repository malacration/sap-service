package br.andrew.sap.controllers.cadastro

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.services.abstracts.Entidade
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.cadastro.SalesPersonsService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.data.domain.PageRequest

/** O Service Layer so conhece "CreditLimit"; a tela le "CreditLine". */
class BuscaClienteLimiteCreditoTest {
    private val service = mock<BusinessPartnersService>()
    private val vendedores = mock<SalesPersonsService>().also { whenever(it.get(any(), any(), any())).thenReturn(OData(linkedMapOf("value" to listOf<Any>()))) }
    private val controller = BusinessPartnersController(service, mock(), mock(), mock(), mock(), mock(), mock(), vendedores, mock())
    private val admin = User("55", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(2), listOf("admin"))
    private val doSap = mapOf("CardCode" to "CLI0001", "CardName" to "FULANO", "CreditLimit" to 1500.5)
    private val mapper = JacksonMappers.kotlin()

    private fun buscar(nome: String? = null, documento: String? = null) =
        mapper.writeValueAsString(controller.get(admin, null, nome, documento, null, PageRequest.of(0, 20)).body!!.content)

    @Test
    fun `busca por documento pede o campo do Service Layer e devolve o limite no campo que a tela le`() {
        whenever(service.crossJoin(any(), any(), any(), any())).thenReturn(OData(linkedMapOf("value" to listOf(
            mapOf("BusinessPartners" to doSap, "BusinessPartners/BPFiscalTaxIDCollection" to mapOf("BPCode" to "CLI0001", "TaxId4" to "111.444.777-35"))))))
        val json = buscar(documento = "11144477735")
        assertTrue("\"CreditLine\":1500.5" in json && "CreditLimit" !in json, json)

        val entidades = argumentCaptor<List<Entidade>>()
        verify(service, org.mockito.kotlin.atLeastOnce()).crossJoin(entidades.capture(), any(), any(), any())
        assertEquals("BusinessPartners(\$select=CardCode,CardName,SalesPersonCode,Phone1,Phone2,CardType,Valid,CreditLimit)",
            entidades.firstValue.first().getExpand())
    }

    @Test
    fun `a lista por nome mostra o mesmo limite`() {
        whenever(service.get(any(), any(), any())).thenReturn(OData(linkedMapOf("value" to listOf(doSap + ("TaxId4" to "111.444.777-35")))))
        assertTrue("\"CreditLine\":1500.5" in buscar(nome = "FULANO"))
    }

    @Test
    fun `cliente lido do SAP e regravado nao leva o limite`() {
        val lido = mapper.readValue(mapper.writeValueAsString(doSap), BusinessPartner::class.java)
        assertEquals(1500.5, lido.CreditLimit)
        assertFalse("Credit" in mapper.writeValueAsString(lido))
    }
}
