package br.andrew.sap.services.comercial.troca

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.self.vendafutura.CampoNovoVendaFutura
import br.andrew.sap.model.self.vendafutura.CamposNovosVendaFutura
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
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.services.security.AuthService
import org.springframework.http.RequestEntity
import org.springframework.http.ResponseEntity
import org.springframework.web.client.RestTemplate
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * U_tipoFrete, U_idTabela (@AR_CF_LINHA) e U_vencimento_original nao existiam no SAP de producao (2026-12-17).
 * A troca le o contrato sem U_tipoFrete, resolve pelo Incoterms do pedido e preenche o campo no objeto; o PUT do
 * contrato vai no batch da troca. Com o campo ainda nao confirmado ele nao pode estar no corpo, senao o Service
 * Layer recusa o batch inteiro (toda troca, de qualquer tipo).
 */
class TrocaPayloadCamposNovosTest {

    private val env = SapEnvrioment("http://sl", "integracao", "x", "BASE")
    private val pedidos = mock<OrdersService>()
    private val contratos = ContratoVendaFuturaService(mock(), mock(), mock(), env, mock())
    private val adiantamentos = mock<DownPaymentService>()
    private val batch = BatchService(mock(), env, mock(), mock())
    private val troca = TrocaContratoService(contratos, pedidos, mock(), mock(), mock(), mock(), mock(), mock(),
        adiantamentos, mock(), mock(), mock(), batch, mock(), mock())

    @BeforeEach
    fun sondaNoAr() {
        CamposNovosVendaFutura.reiniciar()
        CamposNovosVendaFutura.exigirConfirmacao()
        val pedido = OrderSales("C0001", "2026-10-08", listOf()).also { it.Incoterms = 9 }
        whenever(pedidos.getById(79769)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(pedido))))
    }

    @AfterEach
    fun limpar() {
        CamposNovosVendaFutura.reiniciar()
        CarimboPortal.desativar(TipoCarimbo.CONTRATO)
    }

    /** Contrato anterior ao campo, como a troca le do SAP: sem U_tipoFrete. */
    private fun contratoAntigo() = Contrato(79769, "C0001",
        mutableListOf(Item("A", "Produto", 10.0, 30.0, 10.0, 0.0, 5.0, "SC").also { it.U_idTabela = 3; it.LineId = 0 }),
        7, "Cliente", 2, 0.0).also { it.DocEntry = 658 }

    /** O que a troca grava: PUT do contrato e POST do boleto novo, no mesmo batch. */
    private fun corpoDoBatch(contrato: Contrato): String {
        val boleto = OrderSales("C0001", "2026-12-17", listOf()).also { it.U_vencimento_original = "2026-12-06" }
        val lista = BatchList().also {
            it.add(BatchMethod.PUT, contrato, contratos)
            it.add(BatchMethod.POST, boleto, adiantamentos)
        }
        return String(batch.body("teste", lista))
    }

    @Test
    fun `UDF ausente - troca resolve o tipo pelo pedido mas o campo nao vai no PUT`() {
        val contrato = contratoAntigo()
        assertEquals(TipoFrete.RETIRADA, troca.tipoFrete(contrato, mutableListOf()))
        assertEquals("RETIRADA", contrato.U_tipoFrete, "a troca preenche o objeto, como antes")

        listOf(false, true).forEach { carimbo ->
            if (carimbo) CarimboPortal.ativar(TipoCarimbo.CONTRATO)
            val corpo = corpoDoBatch(contrato)
            assertTrue(corpo.contains("PUT /b1s/v1/AR_CONTRATO_FUTURO(658)"), corpo)
            assertTrue(corpo.contains("\"U_cardCode\":\"C0001\""), "o resto do contrato continua no PUT")
            assertFalse(corpo.contains("U_tipoFrete"), "carimbo=$carimbo: $corpo")
            assertFalse(corpo.contains("U_idTabela"), "carimbo=$carimbo: $corpo")
            assertFalse(corpo.contains("U_vencimento_original"), "carimbo=$carimbo: $corpo")
        }
    }

    @Test
    fun `UDF confirmado - o campo vai no PUT`() {
        CampoNovoVendaFutura.entries.forEach { CamposNovosVendaFutura.ativar(it) }
        val contrato = contratoAntigo()
        troca.tipoFrete(contrato, mutableListOf())
        val corpo = corpoDoBatch(contrato)
        assertTrue(corpo.contains("\"U_tipoFrete\":\"RETIRADA\""), corpo)
        assertTrue(corpo.contains("\"U_idTabela\":3"), corpo)
        assertTrue(corpo.contains("\"U_vencimento_original\":\"2026-12-06\""), corpo)
    }

    @Test
    fun `sonda falhou mas o SAP devolveu os campos - o PUT da troca nao apaga o que ja esta gravado`() {
        // sonda no ar e nada confirmado (ex.: o Service Layer estava fora no boot)
        assertTrue(CamposNovosVendaFutura.pendentes().containsAll(listOf(CampoNovoVendaFutura.TIPO_FRETE, CampoNovoVendaFutura.ID_TABELA_LINHA)))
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

        val corpo = String(batch.body("teste", BatchList().also { it.add(BatchMethod.PUT, contrato, servico) }))
        assertTrue(corpo.contains("\"U_tipoFrete\":\"ENTREGA\""), corpo)
        assertTrue(corpo.contains("\"U_idTabela\":3"), corpo)
        assertTrue(CamposNovosVendaFutura.pendentes() == listOf(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL),
            "so os campos que vieram na leitura ligam")
    }

    @Test
    fun `leitura do SAP sem os campos nao liga nada`() {
        CamposNovosVendaFutura.registrarLeituraDoContrato(OData(linkedMapOf("DocEntry" to 658,
            "AR_CF_LINHACollection" to listOf(mapOf("LineId" to 0)))))
        assertEquals(CampoNovoVendaFutura.entries.toList(), CamposNovosVendaFutura.pendentes())
    }
}
