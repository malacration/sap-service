package br.andrew.sap.services.autorizacao

import br.andrew.sap.controllers.autorizacao.AutorizacaoController
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.model.sistema.StatusAutorizacao
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.SaldoContratoVendaFuturaService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.comercial.correcao.BloqueioDecisaoContrato
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.ResourceAccessException
import java.time.Duration

/** Aprovar de novo depois de uma resposta perdida nao pode criar outra cotacao nem passar por cima da situacao do contrato. */
class AprovacaoRepetidaTest {
    private val cotacoes = mock<QuotationsService>()
    private val desconto = mock<AprovacaoDescontoService>()
    private val contratos = mock<ContratoVendaFuturaService>()
    private val saldo = mock<SaldoContratoVendaFuturaService>()
    private val bloqueio = mock<BloqueioDecisaoContrato>()
    private val contrato = Contrato(1, "C0001", mutableListOf(), 7, "Cliente", 2, 0.0).also { it.DocEntry = 658 }
    private val service = spy(AutorizacaoService(mock(), mock(), mock(), cotacoes, mock(), mock(), mock())).also {
        it.prontaParaAprovar()
        it.contratos = contratos
        it.saldoContrato = saldo
        it.bloqueioDecisao = bloqueio
        it.aprovacaoDesconto = desconto
    }
    // lido antes de comecar um doReturn: ler do spy no meio dele quebraria o Mockito
    private val odbc = service.odbc
    private val autorizacao = Autorizacao("COTACAO", "X", "C0001", """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","U_venda_futura":658,
        "DocumentLines":[{"ItemCode":"A","Quantity":"2"},{"ItemCode":"A","Quantity":"3"}]}""").also { it.Code = 12 }

    private fun documento(numero: Int) = OData(linkedMapOf("value" to
        """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DocumentLines":[],"DocEntry":$numero,"DocNum":"$numero"}"""))
    private fun noSap(vararg linhas: Map<String, Any?>) = doReturn(QueryResponse(rows = linhas.toList(), rowCount = linhas.size)).whenever(odbc)
        .consultar(argThat { contains("\"OQUT\" c\nINNER") }, eq(mapOf("cliente" to "C0001", "contrato" to 658, "antes" to 100)), any())
    private fun linha(cotacao: Int, item: String, quantidade: String) = mapOf("DocEntry" to cotacao, "DocNum" to cotacao, "Item" to item, "Quantidade" to quantidade)

    @BeforeEach fun preparar() {
        doReturn(autorizacao).whenever(service).get(12)
        doReturn(OData(linkedMapOf())).whenever(service).update(any(), any())
        doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(contrato)))).whenever(contratos).getById(any<Int>())
        whenever(desconto.preparar(any(), any<br.andrew.sap.model.sap.documents.Quotation>(), any(), any()))
            .thenAnswer { it.getArgument<br.andrew.sap.model.sap.documents.Quotation>(1).also { d -> d.U_lib_desconto = "lib1" } }
        whenever(cotacoes.save(any())).doReturn(documento(101))
        noSap()
    }
    private fun respostaPerdida() {
        doThrow(ResourceAccessException("timeout")).whenever(cotacoes).save(any())
        assertThrows<AprovacaoIncertaException> { service.aprovar(12, "gerente") }
        assertTrue(autorizacao.U_tentativa!!.startsWith("100|") && autorizacao.U_tentativa!!.endsWith("|lib1"), autorizacao.U_tentativa)
        assertEquals(StatusAutorizacao.PENDENTE, autorizacao.U_status)
    }

    @Test fun `a repeticao aproveita a cotacao criada, mesmo com o contrato ja bloqueado, e liga o desconto a ela`() {
        respostaPerdida()
        noSap(linha(101, "A", "9"), linha(102, "A", "5.000000"))
        whenever(cotacoes.getById(102)).doReturn(documento(102))
        doThrow(SituacaoRecusadaException("bloqueado")).whenever(bloqueio).exigirLiberado(658)

        service.aprovar(12, "gerente")

        verify(cotacoes, times(1)).save(any())
        assertEquals(StatusAutorizacao.APROVADO to 102, autorizacao.U_status to autorizacao.U_docEntryCriado)
        verify(desconto).vincular(eq("lib1"), eq("COTACAO"), argThat { docEntry == 102 })
    }

    @Test fun `venda retida com desconto no cabecalho nao cria documento nem marca a tentativa, e pode ser rejeitada`() {
        val retida = Autorizacao("COTACAO", "X", "C0001", """{"CardCode":"C0001","BPL_IDAssignedToInvoice":"2","DiscountPercent":5.0,
            "DocumentLines":[{"ItemCode":"A","Quantity":"2"}]}""").also { it.Code = 12 }
        doReturn(retida).whenever(service).get(12)
        val erro = assertThrows<SituacaoRecusadaException> { service.aprovar(12, "gerente") }
        assertTrue(erro.message!!.contains("Rejeite esta autorização"), erro.message)
        verify(cotacoes, never()).save(any())
        assertEquals(StatusAutorizacao.PENDENTE to null, retida.U_status to retida.U_tentativa)
        service.rejeitar(12, "gerente", null)
        assertEquals(StatusAutorizacao.REJEITADO, retida.U_status)
    }

    @Test fun `aprovacao que nem saiu nao fica incerta, e a proxima cria na hora`() {
        doThrow(org.springframework.web.client.ResourceAccessException("I/O error", java.net.ConnectException("Connection refused"))).doReturn(documento(104)).whenever(cotacoes).save(any())
        assertThrows<br.andrew.sap.services.abstracts.SapIndisponivelException> { service.aprovar(12, "gerente") }
        assertEquals(StatusAutorizacao.PENDENTE, autorizacao.U_status)
        service.aprovar(12, "gerente")
        assertEquals(104, autorizacao.U_docEntryCriado)
    }

    @Test fun `sem achar a cotacao, espera a carencia antes de criar de novo`() {
        respostaPerdida()
        doReturn(documento(103)).whenever(cotacoes).save(any())
        assertThrows<AprovacaoIncertaException> { service.aprovar(12, "gerente") }
        assertThrows<AprovacaoIncertaException> { service.rejeitar(12, "gerente", null) }
        verify(cotacoes, times(1)).save(any())

        service.carencia = Duration.ZERO
        service.aprovar(12, "gerente")
        assertEquals(103, autorizacao.U_docEntryCriado)
    }

    @Test fun `o segundo clique depois de aprovar devolve a mesma aprovacao, e outro aprovador e avisado`() {
        service.aprovar(12, "gerente")
        assertEquals(101, service.aprovar(12, "gerente").U_docEntryCriado)
        assertThrows<SituacaoRecusadaException> { service.aprovar(12, "outro") }
        verify(cotacoes, times(1)).save(any())
    }

    @Test fun `rascunho a espera de credito tem mensagem propria e a rejeicao continua possivel`() {
        autorizacao.U_tentativa = "100|RASCUNHO|lib1"
        assertTrue(assertThrows<AprovacaoNoRascunhoException> { service.aprovar(12, "gerente") }.message!!.contains("aprovação de crédito"))
        verify(cotacoes, never()).save(any())
        service.rejeitar(12, "gerente", null)
        assertEquals(StatusAutorizacao.REJEITADO, autorizacao.U_status)
    }

    @Test fun `rejeitar anota o contrato como alterado, para o saldo guardado nao mostrar mais a retirada`() {
        val minuto = Duration.ofMinutes(1)
        assertEquals(false, service.travaContrato.alteradoNosUltimos(658, minuto))
        service.rejeitar(12, "gerente", null)
        assertEquals(true, service.travaContrato.alteradoNosUltimos(658, minuto))
    }

    @Test fun `recusa do SAP libera a proxima tentativa na hora`() {
        doThrow(HttpClientErrorException(HttpStatus.BAD_REQUEST)).whenever(cotacoes).save(any())
        assertThrows<HttpClientErrorException> { service.aprovar(12, "gerente") }
        assertEquals("-", autorizacao.U_tentativa)
        doReturn(documento(104)).whenever(cotacoes).save(any())
        assertEquals(104, service.aprovar(12, "gerente").U_docEntryCriado)
    }

    @Test fun `rejeitar nao esconde a cotacao que a aprovacao anterior criou`() {
        respostaPerdida()
        noSap(linha(102, "A", "5"))
        whenever(cotacoes.getById(102)).doReturn(documento(102))
        assertTrue(assertThrows<SituacaoRecusadaException> { service.rejeitar(12, "gerente", null) }.message!!.contains("102"))
        assertEquals(StatusAutorizacao.PENDENTE, autorizacao.U_status)
    }

    @Test fun `aprovar confere o saldo do contrato com a soma de cada produto`() {
        doThrow(SituacaoRecusadaException("sem saldo")).whenever(saldo).exigirSaldo(658, mapOf("A" to java.math.BigDecimal("5")), true)
        org.junit.jupiter.api.assertThrows<SituacaoRecusadaException> { service.aprovar(12, "gerente") }
        verify(cotacoes, never()).save(any())
    }

    /** Contrato concluido com 5 de A a entregar, com a conta de saldo de verdade. */
    private fun concluidoComSaldo(): StatusContratoVendaFuturaService {
        val consulta = mock<OdbcClient>()
        whenever(consulta.consultar(any(), any(), any())).doReturn(QueryResponse(rows = listOf(
            mapOf("Item" to "A", "Contratado" to "5", "Entregue" to "0", "Reservado" to "0"))))
        val concluido = Contrato(1, "C0001", mutableListOf(), 7, "Cliente", 2, 0.0).also { it.DocEntry = 658; it.U_status = Status.concluido }
        doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(concluido)))).whenever(contratos).getById(any<Int>())
        return mock<StatusContratoVendaFuturaService>().also { service.saldoContrato = SaldoContratoVendaFuturaService(consulta, it, mock()) }
    }

    @Test fun `aprovar reabre o contrato uma vez, antes de anotar a tentativa e criar a cotacao`() {
        val status = concluidoComSaldo()
        service.aprovar(12, "gerente")
        inOrder(status, service, cotacoes) {
            verify(status).atualizar(eq(658), eq(Status.aberto), eq(Status.concluido), anyOrNull(), anyOrNull())
            verify(service).update(any(), any())
            verify(cotacoes).save(any())
        }
    }

    @Test fun `aprovacao recusada ou que so aproveita a cotacao ja criada nao mexe no status do contrato`() {
        val status = concluidoComSaldo()
        whenever(contratos.temTituloVencidoNoContrato("C0001", 658)).doReturn(true)
        assertThrows<SituacaoRecusadaException> { service.aprovar(12, "gerente") }
        verify(cotacoes, never()).save(any())
        autorizacao.U_tentativa = "100|${java.time.OffsetDateTime.now()}|lib1"
        noSap(linha(102, "A", "5"))
        whenever(cotacoes.getById(102)).doReturn(documento(102))
        assertEquals(102, service.aprovar(12, "gerente").U_docEntryCriado)
        verify(status, never()).atualizar(any(), any(), any(), anyOrNull(), anyOrNull())
    }

    @Test fun `decisao pendente, contrato fechado ou titulo vencido na hora de aprovar respondem 409 sem criar`() {
        val autorizadores = mock<AutorizadorService>().also { whenever(it.podeAutorizar(any(), any())).doReturn(true) }
        val mvc = MockMvcBuilders.standaloneSetup(AutorizacaoController(service, autorizadores, AutorizacoesPendentes(service, autorizadores))).setMessageConverters(JacksonMappers.springHttpConverter()).build()
        val aprovar = { texto: String -> mvc.perform(post("/autorizacao/12/aprovar").principal(User("9", "Gerente", UserOriginEnum.EmployeesInfo, "gerente", bussinesPlace = listOf(2))))
            .andExpect(status().isConflict).andExpect(jsonPath("$.mensagem").value(org.hamcrest.Matchers.containsString(texto))) }

        whenever(contratos.temTituloVencidoNoContrato("C0001", 658)).doReturn(true)
        aprovar("vencido")
        doThrow(SituacaoRecusadaException("O contrato foi cancelado")).whenever(saldo).exigirNaoEncerrado(any())
        aprovar("cancelado")
        doThrow(SituacaoRecusadaException("aguardando decisão")).whenever(bloqueio).exigirLiberado(658)
        aprovar("aguardando decisão")

        verify(cotacoes, never()).save(any())
        verify(service, never()).update(any(), any())
        service.travaContrato.executarAutorizacao(12) { aprovar("sendo decidida") }
    }
}
