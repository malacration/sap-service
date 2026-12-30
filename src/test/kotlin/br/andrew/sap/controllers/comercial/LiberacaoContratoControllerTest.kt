package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** Solicitacao de liberacao: mesma regra de acesso da troca (por papel em AcessoContratoVendaFuturaTest). */
class LiberacaoContratoControllerTest {

    private val liberacao = mock<LiberacaoContratoService>()
    private val contratos = mock<ContratoVendaFuturaService>().also {
        val c = Contrato(79769, "C0001", mutableListOf(Item("A", "Racao", 52.91, 10.0, 53.0, 0.0, 1.0, "SC")), 7, "Cliente", 2, 0.0)
        whenever(it.getById(658)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(c))))
    }
    private val controller = LiberacaoContratoController(liberacao, contratos)

    private fun usuario(id: String, vararg roles: String) =
        User(id, "Fulano", UserOriginEnum.SalePerson, "f", "", "", listOf(2), roles.toList())

    @Test
    fun `vendedor de outro contrato nao dispara aviso`() {
        val erro = assertThrows<ResponseStatusException> {
            controller.solicitar(658, SolicitacaoLiberacaoDto("FRETE_TROCA"), usuario("3", "vendedor"))
        }
        assertEquals(HttpStatus.FORBIDDEN, erro.statusCode)
        verify(liberacao, never()).solicitar(any(), anyOrNull(), any(), anyOrNull(), any())
    }

    @Test
    fun `vendedor de outro contrato nao troca codigo`() {
        val erro = assertThrows<ResponseStatusException> {
            controller.trocarCodigo(658, TrocaCodigoDto("FRETE_TROCA", "123456"), usuario("3", "vendedor"))
        }
        assertEquals(HttpStatus.FORBIDDEN, erro.statusCode)
        verify(liberacao, never()).trocarCodigo(any(), any(), anyOrNull(), any())
    }

    @Test
    fun `vendedor do contrato e vendedor_admin podem solicitar e o nonce leva a origem`() {
        controller.solicitar(658, SolicitacaoLiberacaoDto("FRETE_TROCA"), usuario("7", "vendedor"))
        controller.solicitar(658, SolicitacaoLiberacaoDto("FRETE_TROCA"), usuario("3", "vendedor_admin"))
        verify(liberacao).solicitar(eq(658), anyOrNull(), eq("FRETE_TROCA"), anyOrNull(),
            eq(br.andrew.sap.services.security.liberacao.Solicitante("7", "Fulano", "SalePerson", "f", slpCode = 7)))
        assertEquals("SalePerson:7", LiberacaoContratoController.solicitante(usuario("7")).chave)
    }
}
