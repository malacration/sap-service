package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.comercial.ContratoNaLista
import br.andrew.sap.services.comercial.ContratosListaService
import br.andrew.sap.services.comercial.FiltroContrato
import br.andrew.sap.services.comercial.FiltrosContratos
import br.andrew.sap.services.comercial.PaginaContratos
import br.andrew.sap.services.comercial.PedidoRecusadoException
import br.andrew.sap.services.comercial.ResumoContrato
import br.andrew.sap.services.comercial.SituacaoResumo
import br.andrew.sap.services.comercial.VendedorDaLista
import br.andrew.sap.services.comercial.leiturasDeTeste
import br.andrew.sap.services.odbc.OdbcException
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal

class ListaContratosHttpTest {
    private val lista = mock<ContratosListaService>()
    private val mvc = MockMvcBuilders.standaloneSetup(ContratoVendaFuturaController(mock(), mock(), mock(), mock(), mock(), mock(),
        mock(), mock(), mock(), mock(), mock(), mock(), 9, mock(), mock(), mock(), mock()).also { it.lista = lista; it.leituras = leiturasDeTeste(); it.leitura = LeituraContratoVendaFutura(mock()) })
        .setMessageConverters(StringHttpMessageConverter(Charsets.UTF_8), JacksonMappers.springHttpConverter())
        .setControllerAdvice(ConsultaEmAndamentoHandler(), VendaFuturaStatusHandler()).build()

    private fun pedir(pedido: MockHttpServletRequestBuilder) =
        mvc.perform(pedido.principal(User("7", "Fulano", UserOriginEnum.SalePerson, "v", "", "", listOf(2), listOf("vendedor"))))

    @Test
    fun `a linha sai com os nomes que a tela ja le, sem usuario do portal`() {
        whenever(lista.primeiraPagina(any(), any())).thenReturn(PaginaContratos(listOf(ContratoNaLista(658, 658, "1", 9, "90", "C1", "Cliente", 60, "Vendedor",
            2, "Filial", "10".toBigDecimal(), "100.5".toBigDecimal(), null, null, 76, "VF 3X", "aberto", "2026-12-10", "40.25".toBigDecimal(),
            "60.25".toBigDecimal(), true, false, listOf("NF 1 solta"))), "contratos?x", 21))
        pedir(get("/contrato-venda-futura")).andExpect(status().isOk).andExpect(content().json("""{"content":[{"DocEntry":658,"DocNum":658,"Series":"1",
            "U_orderDocEntry":9,"OrderDocNum":"90","U_cardCode":"C1","U_cardName":"Cliente","U_vendedor":60,"SalesEmployeeName":"Vendedor","U_filial":2,
            "Bplname":"Filial","U_valorFrete":10,"U_valorProdutos":100.5,"U_Localidade":null,"U_RegiaoCode":null,"U_condicaoPagamento":76,
            "CondicaoPagamentoNome":"VF 3X","U_status":"aberto","U_dataCriacao":"2026-12-10","Entregue":40.25,"AEntregar":60.25,"Desbalanceado":true,
            "TituloVencido":false,"Problemas":["NF 1 solta"]}],"nextLink":"contratos?x","total":21}""", JsonCompareMode.STRICT))
        verify(lista).primeiraPagina(any(), org.mockito.kotlin.eq(FiltrosContratos(setOf(Status.aberto))))
    }

    @Test
    fun `filtros da url, e o que nao existe e 400`() {
        whenever(lista.primeiraPagina(any(), any())).thenReturn(PaginaContratos(emptyList(), "", 0))
        pedir(get("/contrato-venda-futura?status=todos&filial=2&cliente=C1&vendedor=-1&idContrato=5&filtros=problema,tituloVencido")).andExpect(status().isOk)
        verify(lista).primeiraPagina(any(), org.mockito.kotlin.eq(FiltrosContratos(null, 5, 2, "C1", -1, setOf(FiltroContrato.problema, FiltroContrato.tituloVencido))))
        pedir(get("/contrato-venda-futura?status=entregue,aberto")).andExpect(status().isOk)
        verify(lista).primeiraPagina(any(), org.mockito.kotlin.eq(FiltrosContratos(setOf(Status.aberto, Status.entregue))))
        listOf("outro", "aberto,outro", "todos,aberto", "aberto,", "ABERTO").forEach {
            pedir(get("/contrato-venda-futura").param("status", it)).andExpect(status().isBadRequest)
        }
        pedir(get("/contrato-venda-futura?filtros=outro")).andExpect(status().isBadRequest)
    }

    @Test
    fun `sap-odbc fora do ar e 503 com mensagem clara, nas tres rotas`() {
        val fora = OdbcException("indisponivel", "tecnico", "detalhe tecnico")
        whenever(lista.primeiraPagina(any(), any())).thenThrow(fora)
        whenever(lista.proximaPagina(any(), any())).thenThrow(fora)
        whenever(lista.vendedores(any())).thenThrow(fora)
        listOf(get("/contrato-venda-futura"), post("/contrato-venda-futura/nextlink").contentType(MediaType.TEXT_PLAIN).content("x"),
            get("/contrato-venda-futura/vendedores")).forEach {
            pedir(it).andExpect(status().isServiceUnavailable)
                .andExpect(jsonPath("$.mensagem").value("Não foi possível consultar os contratos agora. Tente novamente em instantes."))
        }
    }

    @Test
    fun `resumo de um contrato, sem contrato e com o sap-odbc fora do ar`() {
        val admin = User("1", "Fulano", UserOriginEnum.EmployeesInfo, "a", "", "", listOf(2), listOf("admin"))
        fun resumo(id: Int) = mvc.perform(get("/contrato-venda-futura/$id?resumo=1").principal(admin))
        val v = "10".toBigDecimal()
        whenever(lista.resumo(657)).thenReturn(ResumoContrato(657, SituacaoResumo.FALTAM, "100".toBigDecimal(), v,
            "30".toBigDecimal(), "65".toBigDecimal(), "5".toBigDecimal(), "90".toBigDecimal(), "70".toBigDecimal(), v,
            BigDecimal.ZERO, BigDecimal.ZERO))
        resumo(657).andExpect(status().isOk).andExpect(content().json("""{"contrato":657,"situacao":"FALTAM","total":100,"frete":10,"entregue":30,
            "aEntregar":65,"freteAEntregar":5,"adiantamentos":90,"recebido":70,"diferenca":10,"entregueSemCobertura":0,"diferencaDasNotas":0}""",
            JsonCompareMode.STRICT))
        whenever(lista.resumo(658)).thenReturn(ResumoContrato(658, SituacaoResumo.CANCELADO, v, v, v, null, null, v, v, null, null, null))
        resumo(658).andExpect(status().isOk).andExpect(content().json("""{"contrato":658,"situacao":"CANCELADO","total":10,"frete":10,"entregue":10,
            "aEntregar":null,"freteAEntregar":null,"adiantamentos":10,"recebido":10,"diferenca":null,"entregueSemCobertura":null,"diferencaDasNotas":null}""",
            JsonCompareMode.STRICT))
        resumo(9).andExpect(status().isNotFound)
        whenever(lista.resumo(7)).thenThrow(OdbcException("indisponivel", "tecnico", "detalhe tecnico"))
        resumo(7).andExpect(status().isServiceUnavailable)
    }

    @Test
    fun `vendedores e link recusado`() {
        whenever(lista.vendedores(any())).thenReturn(listOf(VendedorDaLista(5, "Vendedor 5")))
        whenever(lista.proximaPagina(any(), any())).thenThrow(PedidoRecusadoException("Página inválida; consulte a lista de novo"))
        pedir(get("/contrato-venda-futura/vendedores")).andExpect(content().json("""[{"codigo":5,"nome":"Vendedor 5"}]""", JsonCompareMode.STRICT))
        pedir(post("/contrato-venda-futura/nextlink").contentType(MediaType.TEXT_PLAIN).content("x")).andExpect(status().isBadRequest)
    }
}
