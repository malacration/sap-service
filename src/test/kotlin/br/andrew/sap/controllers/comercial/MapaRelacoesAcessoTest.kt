package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.comercial.MapaRelacoesResponse
import br.andrew.sap.model.sap.documents.DocumentTypes
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.MapaRelacoesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.financeiro.ContrapartidaDocumento
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.TestingAuthenticationToken

/**
 * Contrato 1 (vendedor 45, filial 2) com o pedido 10, a nota 20 e o adiantamento 30, que nao tem vendedor e e de outra filial. O
 * adiantamento esta conciliado com a nota 99 (vendedor 50, filial 3), de outra venda, e com um documento de tipo desconhecido.
 */
class MapaRelacoesAcessoTest {
    private val contratos = mock<ContratoVendaFuturaService>()
    private val pedidos = mock<OrdersService>()
    private val notas = mock<InvoiceService>()
    private val adiantamentos = mock<DownPaymentService>()
    private val conciliacoes = mock<InternalReconciliationsService>()
    private val clientes = mock<BusinessPartnersService>()
    private val sql = mock<SqlQueriesService>()
    private val controller = MapaRelacoesController(MapaRelacoesService(contratos, pedidos, mock<QuotationsService>(), notas, mock(),
        adiantamentos, mock(), clientes, conciliacoes, mock(), sql))

    init {
        val contrato = Contrato(10, "C1", mutableListOf(), 45, "Cliente", 2).also { it.DocEntry = 1 }
        whenever(contratos.getById(1)).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(contratos.get(any<Filter>())).thenReturn(OData(linkedMapOf("value" to emptyList<Any>())))
        whenever(clientes.getById("'C1'")).thenReturn(OData(linkedMapOf("CardCode" to "C1", "CardName" to "Cliente")))
        documento(pedidos, 10, vendedor = 45, filial = 2, contrato = null)
        documento(notas, 20, vendedor = 45, filial = 2, contrato = 1)
        documento(notas, 99, vendedor = 50, filial = 3, contrato = null)
        documento(adiantamentos, 30, vendedor = -1, filial = 3, contrato = 1)
        whenever(conciliacoes.contrapartidasDocumentos(30, DocumentTypes.oDownPayments.value)).thenReturn(listOf(
            ContrapartidaDocumento(DocumentTypes.oInvoices.value, 99), ContrapartidaDocumento(987654, 5)))
    }

    private fun documento(servico: EntitiesService<Document>, id: Int, vendedor: Int, filial: Int, contrato: Int?) {
        fun dados() = OData(linkedMapOf("DocEntry" to id, "DocNum" to "$id", "CardCode" to "C1", "SalesPersonCode" to vendedor,
            "BPL_IDAssignedToInvoice" to "$filial", "U_venda_futura" to contrato, "DocTotal" to "10.0", "DocumentLines" to emptyList<Any>()))
        whenever(servico.getById(id)).thenReturn(dados())
        if (contrato != null)
            whenever(servico.getAll(eq(Document::class.java), any<Filter>())).thenReturn(listOf(dados().tryGetValue<Document>()))
    }

    private fun usuario(papel: String, vararg filiais: Int, vendedor: Int? = null) = User("7", "Fulano", UserOriginEnum.EmployeesInfo, "f",
        bussinesPlace = filiais.toList(), roles = listOf(papel)).also { it.salesPersonCode = vendedor }

    private fun MapaRelacoesResponse.ids() = nodes.map { it.id }.toSet()
    private fun MapaRelacoesResponse.coerente() = assertTrue(edges.all { it.from in ids() && it.to in ids() }, edges.toString())
    private fun negado(tipo: String, id: Int, usuario: User) =
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<AcessoContratoNegadoException> { controller.mapa(tipo, id, usuario) }.statusCode)

    @Test
    fun `quem nao ve o contrato nao recebe o mapa dele nem por um documento dele`() {
        listOf(usuario("vendedor_admin", 3), usuario("vendedor", 2, vendedor = 46), usuario("vendedor_viewer", 3),
            usuario("vf_adiantamento", 3), usuario("cobranca", 2), usuario("controladoria", 2)).forEach {
            negado("contrato", 1, it)
            negado("nota-fiscal", 20, it)
            negado("adiantamento", 30, it)
        }
        verify(clientes, never()).getById(any<String>())
        verifyNoInteractions(conciliacoes, sql)
    }

    @Test
    fun `quem ve o contrato recebe os documentos dele, sem os de outra venda nem os de tipo desconhecido`() {
        listOf(usuario("vendedor_admin", 2), usuario("vendedor_viewer", 2), usuario("vf_devolucao_entrega", 2),
            usuario("vendedor", vendedor = 45)).forEach {
            val mapa = controller.mapa("contrato", 1, it)
            assertEquals(setOf("CLIENTE:C1", "CONTRATO:1", "PEDIDO:10", "NOTA_FISCAL:20", "ADIANTAMENTO:30"), mapa.ids(), it.roles.toString())
            mapa.coerente()
        }
        verify(conciliacoes, never()).contrapartidasDocumentos(99, DocumentTypes.oInvoices.value)
    }

    @Test
    fun `admin continua vendo tudo`() {
        val mapa = controller.mapa("contrato", 1, usuario("admin"))
        assertEquals(setOf("CLIENTE:C1", "CONTRATO:1", "PEDIDO:10", "NOTA_FISCAL:20", "ADIANTAMENTO:30", "NOTA_FISCAL:99", "OUTRO:5"), mapa.ids())
        mapa.coerente()
    }

    @Test
    fun `documento sem contrato segue o vendedor e a filial dele`() {
        listOf(usuario("vendedor_admin", 2), usuario("vendedor", 3, vendedor = 45), usuario("vendedor_viewer", 2)).forEach { negado("nota-fiscal", 99, it) }
        listOf(usuario("vendedor_admin", 3), usuario("vendedor", vendedor = 50), usuario("vendedor_viewer", 3)).forEach {
            assertEquals("NOTA_FISCAL:99", controller.mapa("nota-fiscal", 99, it).root)
        }
    }

    @Test
    fun `tipo desconhecido e login sem usuario do portal sao recusados sem ler nada`() {
        org.mockito.Mockito.clearInvocations(contratos, pedidos, notas, adiantamentos)
        listOf("recebimento", "cliente", "outro", "x").forEach { tipo ->
            assertThrows<Exception> { controller.mapa(tipo, 1, usuario("vendedor_admin", 2)) }
        }
        assertThrows<AcessoContratoNegadoException> { controller.mapa("contrato", 1, TestingAuthenticationToken("x", "y")) }
        org.mockito.kotlin.verifyNoMoreInteractions(contratos, pedidos, notas, adiantamentos)
    }
}
