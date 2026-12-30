package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.batch.respostaMultipartSap
import br.andrew.sap.services.comercial.troca.PreviaDivergenteException
import br.andrew.sap.services.comercial.troca.ResultadoTrocaIncertoException
import br.andrew.sap.services.comercial.troca.PreviaTroca
import br.andrew.sap.services.comercial.troca.SaldoFreteTroca
import br.andrew.sap.services.comercial.troca.TrocaContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.whenever
import org.mockito.kotlin.verify
import org.mockito.kotlin.never
import org.mockito.kotlin.any
import org.springframework.web.server.ResponseStatusException
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.rastreio.OcultaUsuarioPortalNaResposta
import org.mockito.kotlin.mock
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal

/** A tela distingue a previa divergente (refaz a previa) do contrato ocupado e da liberacao faltante. */
class TrocaContratoControllerTest {

    @Test
    fun `outro vendedor nao consulta nem executa troca`() {
        val service = mock<TrocaContratoService>()
        val contratos = mock<ContratoVendaFuturaService>()
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 10.0, 1.0, 10.0, 0.0, 1.0, "UN")), 7, "Cliente", 2)
        whenever(contratos.getById("658")).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        val controller = TrocaContratoController(service, contratos, br.andrew.sap.services.comercial.leiturasDeTeste())
        val user = User("3", "Fulano", UserOriginEnum.SalePerson, "f", "", "", listOf(), listOf("vendedor"))
        val pedido = PedidoTroca("658")
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { controller.previa(pedido, user) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { controller.troca(pedido, user) }.statusCode)
        verify(service, never()).previa(any(), any())
        verify(service, never()).executar(any(), any())
    }

    @Test
    fun `sem conexao com o SAP a troca responde 503 com nada gravado`() {
        val controller = TrocaContratoController(mock(), mock(), br.andrew.sap.services.comercial.leiturasDeTeste())
        val resposta = controller.indisponivel(br.andrew.sap.services.abstracts.SapIndisponivelException(java.net.ConnectException("x")))
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resposta.statusCode)
        assertEquals("NADA_GRAVADO", resposta.body!!["codigo"])
    }

    @Test
    fun `troca que cria adiantamento avisa o numero e que falta o boleto`() {
        val service = mock<TrocaContratoService>()
        val contratos = mock<ContratoVendaFuturaService>()
        val contrato = Contrato(10, "TESTE", mutableListOf(Item("A", "A", 10.0, 1.0, 10.0, 0.0, 1.0, "UN")), 7, "Teste", 2)
        whenever(contratos.getById("658")).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        val controller = TrocaContratoController(service, contratos, br.andrew.sap.services.comercial.leiturasDeTeste())
        val user = User("7", "Teste", UserOriginEnum.SalePerson, "teste", "", "", listOf(), listOf("vendedor"))
        val devolucao = 201 to """{"DocObjectCode":"oCreditNotes","DocEntry":40,"DocNum":4}"""
        fun avisos(vararg partes: Pair<Int, String?>): List<String> {
            val respostas = respostaMultipartSap(*partes)
            whenever(service.executar(any(), any())).thenReturn(respostas)
            return controller.troca(PedidoTroca("658"), user).also { assertEquals(respostas, it.respostas) }.avisos
        }

        val adiantamento = 201 to """{"DocObjectCode":"oDownPayments","DocEntry":900,"DocNum":77}"""
        val boletoExistente = 200 to """{"DocObjectCode":"oDownPayments","DocEntry":33,"DocNum":3}"""
        assertEquals(listOf(77, 78).map { "O adiantamento $it foi criado sem boleto. Gere o boleto pela cobrança." },
            avisos(204 to null, boletoExistente, devolucao, adiantamento, adiantamento,
                201 to """{"DocObjectCode":"oDownPayments","DocEntry":901,"DocNum":78}"""))
        assertEquals(emptyList<String>(), avisos(204 to null, boletoExistente, devolucao))
        assertEquals(listOf("O adiantamento com DocEntry 902 foi criado sem boleto. Gere o boleto pela cobrança."),
            avisos(201 to """{"DocObjectCode":"oDownPayments","DocEntry":902}"""))
        // O SAP já gravou: o corpo ilegível não altera a resposta da troca.
        assertEquals(emptyList<String>(), avisos(201 to "{inválido"))
    }

    @Test
    fun `posta troca e serializa o lote sem os logins de criacao e alteracao`() {
        val service = mock<TrocaContratoService>()
        val contratos = mock<ContratoVendaFuturaService>()
        val contrato = Contrato(10, "TESTE", mutableListOf(), 7, "Teste", 2)
        whenever(contratos.getById("658")).thenReturn(
            OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato)))
        )
        val criador = "00000000000"
        val alterador = "00000000001"
        val lote = respostaMultipartSap(
            201 to """{"DocObjectCode":"oDownPayments","DocEntry":900,"DocNum":77,
                "U_portal_criado_por":"$criador","U_portal_alterado_por":"$alterador","U_portal_criado_sap":"E1/V7"}"""
        )
        whenever(service.executar(any(), any())).thenReturn(lote)
        val controller = TrocaContratoController(service, contratos, br.andrew.sap.services.comercial.leiturasDeTeste())
        val usuario = User("7", "Teste", UserOriginEnum.SalePerson, "teste", "", "", listOf(), listOf("vendedor"))
        val mvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(OcultaUsuarioPortalNaResposta())
            .setMessageConverters(JacksonMappers.springHttpConverter())
            .build()

        val resposta = mvc.perform(post("/contrato-venda-futura/troca").principal(usuario)
            .contentType(MediaType.APPLICATION_JSON).content("""{"docEntry":"658"}""")).andReturn().response

        assertEquals(200, resposta.status)
        val json = resposta.contentAsString
        assertFalse(json.contains(criador) || json.contains(alterador), "A resposta da troca não pode expor os logins.")
        val leitor = JacksonMappers.plain()
        val envelope = leitor.readTree(json)
        assertEquals("O adiantamento 77 foi criado sem boleto. Gere o boleto pela cobrança.",
            envelope["avisos"][0].stringValue())
        val parte = envelope["respostas"][0]
        assertEquals(201, parte["statusCode"].asInt())
        val corpo = parte["body"].stringValue()
        val documento = leitor.readTree(corpo.substring(corpo.indexOf('{')))
        assertEquals(900, documento["DocEntry"].asInt())
        assertEquals("E1/V7", documento["U_portal_criado_sap"].stringValue())
        assertTrue(documento["U_portal_criado_por"].isNull && documento["U_portal_alterado_por"].isNull)
        assertTrue(lote.single().body.orEmpty().contains(criador) && lote.single().body.orEmpty().contains(alterador))
    }

    @Test
    fun `falha de rede na troca retorna resultado incerto`() {
        val service = mock<TrocaContratoService>()
        val contratos = mock<ContratoVendaFuturaService>()
        val contrato = Contrato(10, "C1", mutableListOf(Item("A", "A", 10.0, 1.0, 10.0, 0.0, 1.0, "UN")), 7, "Cliente", 2)
        whenever(contratos.getById("658")).thenReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato))))
        whenever(service.executar(any(), any())).thenThrow(org.springframework.web.client.ResourceAccessException("timeout"))
        val controller = TrocaContratoController(service, contratos, br.andrew.sap.services.comercial.leiturasDeTeste())
        val user = User("7", "Fulano", UserOriginEnum.SalePerson, "f", "", "", listOf(), listOf("vendedor"))
        val ex = assertThrows<ResultadoTrocaIncertoException> { controller.troca(PedidoTroca("658"), user) }
        val response = controller.resultadoIncerto(ex)
        assertEquals(HttpStatus.GATEWAY_TIMEOUT, response.statusCode)
        assertEquals("RESULTADO_INCERTO", response.body!!["codigo"])
    }

    @Test
    fun `previa divergente responde 409 com o codigo e a previa recalculada`() {
        val z = BigDecimal.ZERO
        val previa = PreviaTroca(658, "ENTREGA", z, z, z, z, z, z, z, z, z, z, SaldoFreteTroca(z, z, null), null, null,
            BigDecimal("10.00"), listOf(), listOf(), listOf(), listOf(), listOf(), listOf())

        val resposta = TrocaContratoController(mock<TrocaContratoService>(), mock(), mock())
            .divergente(PreviaDivergenteException("frete de R$ 1.00 para R$ 2.00", previa))

        assertEquals(HttpStatus.CONFLICT, resposta.statusCode)
        val corpo = resposta.body!!
        assertEquals("PREVIA_DIVERGENTE", corpo["codigo"])
        assertSame(previa, corpo["previa"])
        assertEquals("Os valores da troca mudaram desde a prévia (frete de R$ 1.00 para R$ 2.00). Revise a prévia e confirme de novo.",
            corpo["mensagem"])
    }

    @Test
    fun `recusa do SAP na troca diz que nada foi gravado`() {
        val resposta = TrocaContratoController(mock<TrocaContratoService>(), mock(), mock())
            .recusada(br.andrew.sap.services.batch.BatchRecusadoException("periodo fechado"))
        assertEquals(HttpStatus.CONFLICT, resposta.statusCode)
        assertEquals("NADA_GRAVADO", resposta.body!!["codigo"])
        assertEquals("periodo fechado", resposta.body!!["mensagem"])
    }
}
