package br.andrew.sap.services.comercial.troca

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.TipoFrete
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.rastreio.TipoCarimbo
import br.andrew.sap.services.security.AuthService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.RequestEntity
import org.springframework.http.ResponseEntity
import org.springframework.web.client.RestTemplate

/**
 * O PUT do contrato no batch da troca substitui o contrato inteiro: U_tipoFrete e U_idTabela (@AR_CF_LINHA) tem
 * que ir nele, senao o SAP apaga o que estava gravado; e o boleto renegociado leva U_vencimento_original.
 * Nao ha filtro em tempo de execucao para campo que ainda nao existe no SAP (decisao 2026-12-17): o Service Layer
 * recusa o batch inteiro (falha fechada) e o controle e a ordem de deploy (.tasks/2026-12-16-vf-decisoes.md).
 */
class TrocaPayloadCamposNovosTest {

    private val env = SapEnvrioment("http://sl", "integracao", "x", "BASE")
    private val pedidos = mock<OrdersService>()
    private val contratos = ContratoVendaFuturaService(mock(), mock(), mock(), env, mock())
    private val adiantamentos = mock<DownPaymentService>()
    private val batch = BatchService(mock(), env, mock(), mock())
    private val troca = TrocaContratoService(contratos, pedidos, mock(), mock(), mock(), mock(), mock(), mock(),
        adiantamentos, mock(), mock(), mock(), batch, mock(), mock(), mock(), mock())

    @BeforeEach
    fun pedidoComRetirada() {
        val pedido = OrderSales("C0001", "2026-10-08", listOf()).also { it.Incoterms = 9 }
        whenever(pedidos.getById(79769)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido))))
    }

    @AfterEach
    fun limpar() = CarimboPortal.desativar(TipoCarimbo.CONTRATO)

    /** Contrato anterior ao campo, como a troca le do SAP: sem U_tipoFrete. */
    private fun contratoAntigo() = Contrato(79769, "C0001",
        mutableListOf(Item("A", "Produto", 10.0, 30.0, 10.0, 0.0, 5.0, "SC").also { it.U_idTabela = 3; it.LineId = 0 }),
        7, "Cliente", 2, 0.0).also { it.DocEntry = 658 }

    /** O que a troca grava: PUT do contrato e POST do boleto novo, no mesmo batch. */
    private fun corpoDoBatch(contrato: Contrato, servico: ContratoVendaFuturaService = contratos): String {
        val boleto = OrderSales("C0001", "2026-12-17", listOf()).also { it.U_vencimento_original = "2026-12-06" }
        val lista = BatchList().also {
            it.add(BatchMethod.PUT, contrato, servico)
            it.add(BatchMethod.POST, boleto, adiantamentos)
        }
        return String(batch.body("teste", lista))
    }

    @Test
    fun `contrato antigo - troca resolve o tipo pelo pedido e os campos novos vao no batch`() {
        val contrato = contratoAntigo()
        assertEquals(TipoFrete.RETIRADA, troca.tipoFrete(contrato, mutableListOf()))

        listOf(false, true).forEach { carimbo ->
            if (carimbo) CarimboPortal.ativar(TipoCarimbo.CONTRATO)
            val corpo = corpoDoBatch(contrato)
            assertTrue(corpo.contains("PUT /b1s/v1/AR_CONTRATO_FUTURO(658)"), corpo)
            assertTrue(corpo.contains("\"U_tipoFrete\":\"RETIRADA\""), "carimbo=$carimbo: $corpo")
            assertTrue(corpo.contains("\"U_idTabela\":3"), "carimbo=$carimbo: $corpo")
            assertTrue(corpo.contains("\"U_vencimento_original\":\"2026-12-06\""), "carimbo=$carimbo: $corpo")
        }
    }

    @Test
    fun `valor ja gravado no SAP volta no PUT da troca`() {
        val rest = mock<RestTemplate>()
        val auth = mock<AuthService>()
        whenever(auth.executeWithValidSession<Any?>(any(), any())).thenAnswer {
            it.getArgument<(Session) -> Any?>(1).invoke(Session("s", "v", 30))
        }
        val doSap = JacksonMappers.plain().readValue("""{"DocEntry":658,"U_orderDocEntry":79769,"U_cardCode":"C0001",
            "U_vendedor":7,"U_cardName":"Cliente","U_filial":2,"U_valorFrete":120.0,"U_tipoFrete":"ENTREGA",
            "AR_CF_LINHACollection":[{"LineId":0,"U_itemCode":"A","U_description":"Produto","U_precoNegociado":10.0,
            "U_quantity":30.0,"U_precoBase":10.0,"U_desconto":0.0,"U_comissao":5.0,"U_MeasureUnit":"SC","U_idTabela":3}]}""",
            LinkedHashMap::class.java)
        @Suppress("UNCHECKED_CAST")
        whenever(rest.exchange(any<RequestEntity<*>>(), eq(OData::class.java)))
            .doReturn(ResponseEntity.ok(OData(doSap as LinkedHashMap<String, Any?>)))
        val servico = ContratoVendaFuturaService(rest, mock(), mock(), env, auth)

        val contrato = servico.getById("658").tryGetValue<Contrato>()
        assertEquals(TipoFrete.ENTREGA, troca.tipoFrete(contrato, mutableListOf()), "valor gravado, nao recalculado")

        val corpo = corpoDoBatch(contrato, servico)
        assertTrue(corpo.contains("\"U_tipoFrete\":\"ENTREGA\""), corpo)
        assertTrue(corpo.contains("\"U_idTabela\":3"), corpo)
    }
}
