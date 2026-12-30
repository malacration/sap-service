package br.andrew.sap.services.autorizacao

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.model.sistema.Autorizador
import br.andrew.sap.model.sistema.TipoDocumentoAutorizacao
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * @AUTORIZACAO e bott_MasterData: sem Code o service layer recusa o POST com
 * "Enter valid code [@AUTORIZACAO.Code]" (erro visto em producao). E motivo sem autorizador
 * nao pode reter documento: ficaria pendente sem ninguem para decidir.
 */
class AutorizacaoServiceTest {

    private val autorizadorService = mock<AutorizadorService>()
    private val service = spy(AutorizacaoService(mock(), mock(), mock(), mock(), mock(), autorizadorService, mock())).also {
        doReturn(OData(linkedMapOf("value" to """{"U_tipoDocumento":"COTACAO","U_motivo":"X","U_cardCode":"C","U_payload":"{}"}""")))
            .whenever(it).save(any())
    }

    private val documento = mock<Document>().also {
        whenever(it.CardCode).doReturn("C001")
    }

    private fun autorizadores(vararg motivos: String) {
        whenever(autorizadorService.getTodos()).doReturn(motivos.map { Autorizador(it, "fulano") })
    }

    private fun enviado(): Autorizacao {
        val captor = argumentCaptor<Autorizacao>()
        verify(service).save(captor.capture())
        return captor.firstValue
    }

    @Test
    fun `motivo sem autorizador nao retem e explica o motivo`() {
        autorizadores("OUTRO_MOTIVO")

        val erro = assertThrows<Exception> {
            service.criar(TipoDocumentoAutorizacao.PEDIDO_VENDA, "CLIENTE_EM_ATRASO", documento, "vendedor")
        }

        assertTrue(erro.message!!.contains("CLIENTE_EM_ATRASO"), erro.message)
        assertTrue(erro.message!!.contains("autorizador"), erro.message)
        verify(service, never()).save(any())
    }

    @Test
    fun `Code vem da sequencia e vai como texto`() {
        autorizadores("CLIENTE_EM_ATRASO")
        doReturn(12).whenever(service).proximoCodigo()

        service.criar(TipoDocumentoAutorizacao.PEDIDO_VENDA, "CLIENTE_EM_ATRASO", documento, "vendedor")

        val autorizacao = enviado()
        assertEquals(12, autorizacao.Code)
        assertEquals("12", autorizacao.Name)
        val json = OData().mapper.writeValueAsString(autorizacao)
        assertTrue(json.contains("\"Code\":\"12\""), json)
    }

    @Test
    fun `maior codigo do SAP ignora ordem de texto e codigo nao numerico`() {
        val pagina = OData(linkedMapOf("value" to listOf(mapOf("Code" to "9"), mapOf("Code" to "10"), mapOf("Code" to "abc"))))
        doReturn(pagina).whenever(service).codigos()

        assertEquals(10, service.maiorCodigoNoSap())
    }

    @Test
    fun `aprovacao de retirada aguarda a trava do contrato`() {
        val orders = mock<br.andrew.sap.services.documents.OrdersService>()
        val trava = br.andrew.sap.services.comercial.TravaContratoVendaFutura(
            org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(org.springframework.data.redis.core.StringRedisTemplate::class.java), true)
        val svc = spy(AutorizacaoService(mock(), mock(), mock(), mock(), orders, autorizadorService, mock())).also { it.travaContrato = trava }
        val pendente = Autorizacao("PEDIDO_VENDA", "X", "C0001",
            """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"U_venda_futura":658}""")
        doReturn(pendente).whenever(svc).get(12)
        trava.executar(658) {
            assertThrows<br.andrew.sap.services.comercial.ContratoOcupadoException> { svc.aprovar(12, "gerente") }
        }
        verify(orders, never()).save(any())
    }

    @Test
    fun `aprovacao liga o LIB_DESCONTO ao pedido criado`() {
        val orders = mock<br.andrew.sap.services.documents.OrdersService>()
        val aprovacao = mock<AprovacaoDescontoService>()
        val svc = spy(AutorizacaoService(mock(), mock(), mock(), mock(), orders, autorizadorService, mock())).also {
            it.aprovacaoDesconto = aprovacao; it.prontaParaAprovar()
        }
        val pendente = Autorizacao("PEDIDO_VENDA", DescontoAcimaComissaoRegra.MOTIVO, "C0001",
            """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[]}""").also { it.Code = 12; it.U_status = br.andrew.sap.model.sistema.StatusAutorizacao.PENDENTE }
        doReturn(pendente).whenever(svc).get(12)
        doReturn(OData(linkedMapOf())).whenever(svc).update(any(), any())
        whenever(aprovacao.preparar(any(), any<br.andrew.sap.model.sap.documents.OrderSales>(), any(), any())).thenAnswer {
            it.getArgument<br.andrew.sap.model.sap.documents.OrderSales>(1).also { d -> d.U_lib_desconto = "lib1" }
        }
        whenever(orders.save(any())).doReturn(OData(linkedMapOf("value" to """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"DocEntry":991}""")))

        svc.aprovar(12, "gerente")

        verify(aprovacao).vincular(org.mockito.kotlin.eq("lib1"), org.mockito.kotlin.eq("PEDIDO"),
            org.mockito.kotlin.argThat { docEntry == 991 })
    }

    @Test
    fun `falha ao ligar o LIB_DESCONTO nao deixa a autorizacao pendente - sem segundo pedido`() {
        val orders = mock<br.andrew.sap.services.documents.OrdersService>()
        val aprovacao = mock<AprovacaoDescontoService>()
        val svc = spy(AutorizacaoService(mock(), mock(), mock(), mock(), orders, autorizadorService, mock())).also {
            it.aprovacaoDesconto = aprovacao; it.prontaParaAprovar()
        }
        val pendente = Autorizacao("PEDIDO_VENDA", DescontoAcimaComissaoRegra.MOTIVO, "C0001",
            """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[]}""").also { it.Code = 12; it.U_status = br.andrew.sap.model.sistema.StatusAutorizacao.PENDENTE }
        doReturn(pendente).whenever(svc).get(12)
        val gravadas = mutableListOf<String?>()
        org.mockito.kotlin.doAnswer { gravadas.add(pendente.U_status); OData(linkedMapOf()) }
            .whenever(svc).update(any(), any())
        whenever(aprovacao.preparar(any(), any<br.andrew.sap.model.sap.documents.OrderSales>(), any(), any())).thenAnswer {
            it.getArgument<br.andrew.sap.model.sap.documents.OrderSales>(1).also { d -> d.U_lib_desconto = "lib1" }
        }
        whenever(orders.save(any())).doReturn(OData(linkedMapOf("value" to """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"DocEntry":991}""")))
        whenever(aprovacao.vincular(any(), any(), any())).thenThrow(RuntimeException("SL fora"))

        svc.aprovar(12, "gerente")

        assertEquals(listOf(br.andrew.sap.model.sistema.StatusAutorizacao.PENDENTE, br.andrew.sap.model.sistema.StatusAutorizacao.APROVADO), gravadas, "a tentativa e anotada antes")
        assertEquals(991, pendente.U_docEntryCriado)
        val ordem = org.mockito.kotlin.inOrder(orders, svc, aprovacao)
        ordem.verify(orders).save(any())
        ordem.verify(svc).update(any(), any())
        ordem.verify(aprovacao).vincular(any(), any(), any())
    }

    @Test
    fun `venda retida guarda quem pediu e, na aprovacao, o documento sai criado por ele e alterado pelo aprovador`() {
        val rastreio = br.andrew.sap.services.rastreio.TipoCarimbo.DOCUMENTO
        val pedinte = br.andrew.sap.model.authentication.User("45", "Vendedor", br.andrew.sap.model.authentication.UserOriginEnum.SalePerson,
            "12345678900", "v@empresa.com.br", bussinesPlace = listOf(2)).also { it.employeeId = 123; it.salesPersonCode = 45 }
        val aprovador = br.andrew.sap.model.authentication.User("9", "Gerente", br.andrew.sap.model.authentication.UserOriginEnum.EmployeesInfo,
            "gerente@empresa.com.br", "gerente@empresa.com.br", bussinesPlace = listOf(2))
        try {
            br.andrew.sap.services.rastreio.CarimboPortal.ativar(rastreio)
            autorizadores("X")
            org.springframework.security.core.context.SecurityContextHolder.getContext().authentication = pedinte
            service.criar(TipoDocumentoAutorizacao.PEDIDO_VENDA, "X",
                Document("C0001", "2027-01-01", listOf(), "2"), "12345678900")
            val payload = enviado().U_payload
            assertTrue(payload.contains("\"U_portal_criado_por\":\"12345678900\"") && payload.contains("\"U_portal_criado_sap\":\"E123/V45\""), payload)

            val orders = mock<br.andrew.sap.services.documents.OrdersService>()
            val svc = spy(AutorizacaoService(mock(), mock(), mock(), mock(), orders, autorizadorService, mock())).also {
                it.identidade = br.andrew.sap.services.rastreio.IdentidadePortalService(mock()); it.prontaParaAprovar()
            }
            val pendente = Autorizacao("PEDIDO_VENDA", "X", "C0001", payload)
                .also { it.Code = 12; it.U_status = br.andrew.sap.model.sistema.StatusAutorizacao.PENDENTE }
            doReturn(pendente).whenever(svc).get(12)
            doReturn(OData(linkedMapOf())).whenever(svc).update(any(), any())
            var carimbo: Any? = null
            whenever(orders.save(any())).thenAnswer {
                carimbo = br.andrew.sap.services.rastreio.CarimboPortal.carimbar(rastreio, mapOf("CardCode" to "C0001"), criacao = true)
                OData(linkedMapOf("value" to """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"DocEntry":991}"""))
            }
            org.springframework.security.core.context.SecurityContextHolder.getContext().authentication = aprovador
            svc.aprovar(12, "gerente@empresa.com.br")

            val corpo = carimbo.toString()
            assertTrue(corpo.contains("\"U_portal_criado_por\":\"12345678900\""), corpo)
            assertTrue(corpo.contains("\"U_portal_criado_sap\":\"E123/V45\""), corpo)
            assertTrue(corpo.contains("\"U_portal_alterado_por\":\"gerente@empresa.com.br\""), corpo)
        } finally {
            br.andrew.sap.services.rastreio.CarimboPortal.desativar(rastreio)
            org.springframework.security.core.context.SecurityContextHolder.clearContext()
        }
    }
}

internal fun AutorizacaoService.prontaParaAprovar() {
    travaContrato = br.andrew.sap.services.comercial.TravaContratoVendaFutura(org.springframework.beans.factory.support.StaticListableBeanFactory()
        .getBeanProvider(org.springframework.data.redis.core.StringRedisTemplate::class.java), true)
    descontoNoCabecalho = br.andrew.sap.services.documents.DescontoNoCabecalho(
        br.andrew.sap.model.impostos.ImpostosDesonerados(listOf(10), listOf(25), listOf(2)))
    odbc = mock()
    whenever(odbc.consultar(org.mockito.kotlin.argThat { contains("AS \"Pedido\"") }, any(), any()))
        .doReturn(br.andrew.sap.services.odbc.QueryResponse(rows = listOf(mapOf("Cotacao" to 100, "Pedido" to 200)), rowCount = 1))
}
