package br.andrew.sap.services.rastreio

import br.andrew.sap.controllers.documents.OrderSalesController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.documents.OrdersService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.kotlin.whenever
import org.springframework.http.ResponseEntity
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/** O login do portal (U_portal_*_por, as vezes o CPF) sai de toda resposta, inclusive do OData cru e do corpo de $batch. */
class SigiloUsuarioPortalTest {
    private val documento = """{"DocEntry":7,"U_portal_criado_por":"12345678900","U_portal_criado_sap":"E1/V2",""" +
        """"U_portal_criado_email":"f@empresa.com.br","U_portal_alterado_por":"98765432100","U_portal_alterado_em":"2026-12-17T10:00:00"}"""
    private val leitor = JacksonMappers.plain()

    @RestController
    class Respostas {
        private val mapa = linkedMapOf<String, Any?>("DocEntry" to 7, "U_portal_criado_por" to "12345678900",
            "U_portal_criado_email" to "f@empresa.com.br", "DocumentLines" to listOf(mapOf("U_portal_alterado_por" to "98765432100")))

        @GetMapping("/odata") fun odata() = OData(linkedMapOf("value" to listOf(mapa)))
        @GetMapping("/texto") fun texto() = """{"U_portal_criado_por": "12345678900", "a": 1}"""
        @GetMapping("/batch") fun batch() = ResponseEntity.ok(listOf(BatchResponse(201,
            "HTTP/1.1 201 Created\r\n\r\n{\"DocEntry\":9,\"U_portal_criado_por\":\"12345678900\",\"U_portal_alterado_por\":\"12345678900\"}", true)))
        @GetMapping("/pagina") fun pagina() = NextLink(listOf(mapa), "p2")
    }

    private val mvc = MockMvcBuilders.standaloneSetup(Respostas()).setControllerAdvice(OcultaUsuarioPortalNaResposta()).build()
    private fun corpo(caminho: String) = mvc.perform(get(caminho)).andReturn().response.contentAsString

    @Test
    fun `respostas serializadas de verdade saem sem o login e com o resto do rastreio`() {
        listOf("/odata", "/texto", "/batch", "/pagina").forEach { caminho ->
            val corpo = corpo(caminho)
            assertFalse(corpo.contains("12345678900") || corpo.contains("98765432100"), "$caminho: $corpo")
        }
        assertTrue(corpo("/odata").contains("f@empresa.com.br"))
        assertTrue(corpo("/batch").contains("DocEntry"))
        assertEquals(1, leitor.readTree(corpo("/texto"))["a"].asInt())
    }

    @Test
    fun `pedido cru do SAP sai sem o login pelo controller de verdade`() {
        val pedidos = mock(OrdersService::class.java)
        whenever(pedidos.getById("7")).thenReturn(OData(linkedMapOf<String, Any?>().also {
            leitor.readValue(documento, Map::class.java).forEach { (k, v) -> it[k.toString()] = v }
        }))
        val controller = OrderSalesController(pedidos, mock(br.andrew.sap.services.stock.ItemsService::class.java),
            mock(br.andrew.sap.services.documents.DownPaymentService::class.java), mock(br.andrew.sap.services.documents.PedidoTesteService::class.java),
            mock(br.andrew.sap.services.pricing.ComissaoService::class.java), mock(br.andrew.sap.services.integracao.TelegramRequestService::class.java),
            mock(org.springframework.context.ApplicationEventPublisher::class.java), mock(br.andrew.sap.services.abstracts.SqlQueriesService::class.java),
            mock(br.andrew.sap.services.cadastro.BusinessPartnersService::class.java), mock(br.andrew.sap.services.logistica.RegiaoService::class.java),
            mock(br.andrew.sap.services.logistica.LocalidadeService::class.java), mock(br.andrew.sap.services.autorizacao.RegraAutorizacaoService::class.java),
            mock(br.andrew.sap.services.autorizacao.AutorizacaoService::class.java), mock(br.andrew.sap.services.logistica.CarregamentoService::class.java),
            false, false)
        val corpo = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(OcultaUsuarioPortalNaResposta()).build()
            .perform(get("/pedido-venda/raw/7")).andReturn().response.contentAsString
        assertFalse(corpo.contains("12345678900") || corpo.contains("98765432100"), corpo)
        assertTrue(corpo.contains("E1/V2") && corpo.contains("2026-12-17T10:00:00"), corpo)
    }

    @Test
    fun `texto com JSON escapado dentro tambem e limpo e o que nao tem o campo volta igual`() {
        val escapado = "{\"U_payload\":\"{\\\"U_portal_criado_por\\\":\\\"12345678900\\\",\\\"CardCode\\\":\\\"C1\\\"}\"}"
        val limpo = SigiloUsuarioPortal.limparTexto(escapado)
        assertFalse(limpo.contains("12345678900"), limpo)
        assertTrue(limpo.contains("CardCode"), limpo)
        val semCampo = mapOf("a" to listOf(mapOf("b" to 1)))
        assertSame(semCampo, SigiloUsuarioPortal.limpar(semCampo))
        val texto = "sem campo"
        assertSame(texto, SigiloUsuarioPortal.limpar(texto))
    }
}

/** Venda retida: o aprovador ve o documento, nao o login de quem pediu; a aprovacao continua com o criador guardado. */
class SigiloAutorizacaoTest {
    @Test
    fun `autorizacao devolvida ao aprovador sai sem o login de quem pediu`() {
        val payload = CarimboPortal.guardarCriador("""{"CardCode":"C1","DocTotal":100.00}""",
            br.andrew.sap.model.authentication.IdentidadePortal("Fulano", "12345678900", 123, 45, "f@empresa.com.br"))
        fun autorizacao() = br.andrew.sap.model.sistema.Autorizacao("17", "DESCONTO", "C1", payload).also {
            it.Code = 3; it.U_status = "PENDENTE"; it.U_motivo = "DESCONTO"; it.U_solicitante = "12345678900"
        }
        val service = mock(br.andrew.sap.services.autorizacao.AutorizacaoService::class.java)
        val autorizadores = mock(br.andrew.sap.services.autorizacao.AutorizadorService::class.java)
        val stored = autorizacao()
        whenever(service.getTodas()).thenReturn(listOf(stored))
        whenever(service.getPendentes()).thenReturn(listOf(stored))
        whenever(autorizadores.motivosDe("aprovador")).thenReturn(setOf("DESCONTO"))
        whenever(service.get(3)).thenReturn(stored)
        val identidade = mock(IdentidadePortalService::class.java)
        whenever(identidade.criadorDe(org.mockito.kotlin.any())).thenReturn(
            br.andrew.sap.model.authentication.IdentidadePortal("Maria Silva", "12345678900", 123, 45))
        whenever(autorizadores.podeAutorizar(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(true)
        val mvc = MockMvcBuilders.standaloneSetup(br.andrew.sap.controllers.autorizacao.AutorizacaoController(service, autorizadores,
            br.andrew.sap.services.autorizacao.AutorizacoesPendentes(service, autorizadores)))
            .setControllerAdvice(OcultaUsuarioPortalNaResposta(identidade)).build()
        val aprovador = br.andrew.sap.model.authentication.User("9", "Aprovador", br.andrew.sap.model.authentication.UserOriginEnum.EmployeesInfo,
            "aprovador", bussinesPlace = listOf())
        listOf("/autorizacao", "/autorizacao/3", "/autorizacao/pendentes").forEach { caminho ->
            val corpo = mvc.perform(get(caminho).principal(aprovador)).andReturn().response.contentAsString
            assertFalse(corpo.contains("12345678900"), "$caminho: $corpo")
            assertTrue(corpo.contains("C1") && corpo.contains("E123/V45") && corpo.contains("Maria Silva"), "$caminho: $corpo")
        }
        // o que fica no SAP (e a aprovacao le) continua com o criador
        assertTrue(payload.contains("12345678900"))
        assertEquals("12345678900", stored.U_solicitante)
        assertEquals(payload, stored.U_payload)
        val fallback = SigiloUsuarioPortal.limpar(stored) as br.andrew.sap.model.sistema.Autorizacao
        assertEquals("Usuário do portal (E123/V45)", fallback.U_solicitante)
    }
    @Test
    fun `aprovacao e rejeicao nao expoem login do autorizador`() {
        val service = mock(br.andrew.sap.services.autorizacao.AutorizacaoService::class.java)
        val autorizadores = mock(br.andrew.sap.services.autorizacao.AutorizadorService::class.java)
        val autorizacao = br.andrew.sap.model.sistema.Autorizacao("17", "DESCONTO", "C1", "{}").also {
            it.Code = 3; it.U_autorizador = "98765432100"
        }
        whenever(service.get(3)).thenReturn(autorizacao)
        val mvc = MockMvcBuilders.standaloneSetup(br.andrew.sap.controllers.autorizacao.AutorizacaoController(service, autorizadores,
            br.andrew.sap.services.autorizacao.AutorizacoesPendentes(service, autorizadores)))
            .setControllerAdvice(OcultaUsuarioPortalNaResposta()).build()
        listOf("APROVADO", "REJEITADO").forEach { status ->
            autorizacao.U_status = status
            val corpo = mvc.perform(get("/autorizacao/3")).andReturn().response.contentAsString
            assertFalse(corpo.contains("98765432100"), corpo)
            assertTrue(corpo.contains("Usuário do portal"), corpo)
            assertEquals("98765432100", autorizacao.U_autorizador)
        }
    }

}
