package br.andrew.sap.services.rastreio

import br.andrew.sap.controllers.comercial.ContratoVendaFuturaController
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** GET /contrato-venda-futura/{id}/historico: papel e filial conferidos no controller, login so para admin. */
class HistoricoContratoEndpointTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val historico = mock<HistoricoContratoService>()
    private val controller = ContratoVendaFuturaController(contratos, mock(), mock(), mock(), mock(), mock(),
        mock(), mock(), mock(), mock(), mock(), mock(), 9, mock(), mock(), mock(), mock()).also {
            it.historico = historico
            it.leitura = br.andrew.sap.controllers.comercial.LeituraContratoVendaFutura(contratos)
            it.leituras = br.andrew.sap.services.comercial.leiturasDeTeste()
        }

    init {
        val contrato = Contrato(1, "C1", mutableListOf(Item("A", "Produto A", 1.0, 1.0, 1.0, 0.0, 0.0, "SC")), 45, "X", 2).also { it.DocEntry = 700 }
        whenever(contratos.getById(700)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(historico.listar(700)).thenReturn(listOf(EventoContrato("x", U_Tipo = "CRIADO", U_Usuario = "12345678900", U_Nome = "Fulano")))
    }

    private fun usuario(roles: List<String>, filiais: List<Int> = listOf(2), slp: Int? = null) =
        User("9", "Fulano", UserOriginEnum.EmployeesInfo, "u", bussinesPlace = filiais, roles = roles).also { it.salesPersonCode = slp }

    @Test
    fun `admin ve o login, vendedor do contrato ve o historico sem o login`() {
        assertEquals("12345678900", controller.historico(700, usuario(listOf("admin"), filiais = listOf())).single().usuario)
        val doVendedor = controller.historico(700, usuario(listOf("vendedor"), slp = 45)).single()
        assertNull(doVendedor.usuario)
        assertEquals("Fulano", doVendedor.nome)
    }

    @Test
    fun `outro vendedor ou outra filial recebe 403 sem ler o historico`() {
        listOf(usuario(listOf("vendedor"), slp = 46), usuario(listOf("vendedor_admin"), filiais = listOf(3))).forEach {
            val erro = assertThrows<ResponseStatusException> { controller.historico(700, it) }
            assertEquals(HttpStatus.FORBIDDEN, erro.statusCode)
        }
        verify(historico, never()).listar(any())
    }
    @Test
    fun `historico omite detalhes antigos com cpf e login para vendedor`() {
        whenever(historico.listar(700)).thenReturn(listOf(EventoContrato("x", U_Tipo = "LIBERACAO_USADA",
            U_Nome = "Nome", U_Usuario = "usuario", U_Detalhe = "solicitada por 12345678900; liberada por login.aprovador")))
        val linha = controller.historico(700, usuario(listOf("vendedor"), slp = 45)).single()
        org.junit.jupiter.api.Assertions.assertNull(linha.detalhe)
    }

}
