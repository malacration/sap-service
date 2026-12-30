package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.sap.cadastro.Regiao
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.FreteContratoService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.documents.OrdersService
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException

/** Um pedido com erro ficava na frente: parava a rodada e nenhum pedido depois dele, nem das outras filiais, virava contrato. */
class CriacaoContratoIsoladaTest {
    private val consultas = mock<SqlQueriesService>()
    private val contratos = mock<ContratoVendaFuturaService>()
    private val pedidos = mock<OrdersService>()
    private val frete = mock<FreteContratoService>()
    private val schedule = VendaFuturaScheduled(mock(), consultas, contratos, mock(), mock(), mock(), pedidos, frete, mock(),
        mock(), mock(), 79, listOf(2, 4), 7, mock())
    private val logger = LoggerFactory.getLogger(VendaFuturaScheduled::class.java) as Logger
    private val log = ListAppender<ILoggingEvent>()

    @BeforeEach fun preparar() {
        log.start(); logger.addAppender(log)
        doAnswer { val numero = Regex("\\d+").find(it.getArgument<Filter>(0).toString())!!.value
            OData(linkedMapOf("value" to """[{"DocEntry":$numero,"DocNum":"$numero","CardCode":"C1","CardName":"Cliente","BPL_IDAssignedToInvoice":"2",
                "DocumentLines":[{"ItemCode":"A","ItemDescription":"Produto","Quantity":"5","U_preco_negociado":10.0,"U_preco_base":10.0,
                "DiscountPercent":0.0,"CommisionPercent":0.0,"MeasureUnit":"SC"}]}]"""))
        }.whenever(pedidos).get(any<Filter>())
        doAnswer { it.getArgument<Contrato>(0) }.whenever(contratos).saveOnly(any())
    }
    @AfterEach fun encerrar() { logger.detachAppender(log) }

    private fun pagina(vararg numeros: Int, proxima: String? = null) = OData(linkedMapOf<String, Any?>("value" to numeros.map { mapOf("DocEntry" to it) })
        .also { if (proxima != null) it["odata.nextLink"] = proxima })
    private fun abertos(filial: Int, resposta: () -> OData) = doAnswer { resposta() }.whenever(consultas)
        .execute(eq(VIEW_PEDIDOS_VENDA_FUTURA_ABERTOS), argThat<List<Parameter>> { any { it.key == "filiais" && it.value == filial } })
    private fun erros() = log.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

    @Test fun `pedido que falha fica no log e os seguintes, da mesma e da outra filial, viram contrato`() {
        abertos(2) { pagina(1, 2, 3) }
        abertos(4) { pagina(4) }
        doAnswer { val c = it.getArgument<Contrato>(0); if (c.U_orderDocEntry == 1) throw IllegalStateException("SAP recusou"); c }.whenever(contratos).saveOnly(any())
        doThrow(IllegalStateException("nao fechou")).whenever(pedidos).close("2")

        schedule.execute()

        verify(pedidos, never()).close("1")
        listOf("2", "3", "4").forEach { verify(pedidos).close(it) }
        assertEquals(2, erros().size, erros().toString())
        assertTrue("DocEntry 1)" in erros()[0] && "DocEntry 2)" in erros()[1], erros().toString())
    }

    @Test fun `sem resposta do SAP ao ler a localidade o pedido espera a proxima rodada, e nasce com ela`() {
        val regiao = mock<Regiao> { on { Code } doReturn "R1" }
        listOf<(Boolean) -> Unit>(
            { fora -> if (fora) doThrow(ResourceAccessException("Read timed out")).whenever(frete).localidadeDoEndereco(any(), anyOrNull(), any())
                else { doReturn(12).whenever(frete).localidadeDoEndereco(any(), anyOrNull(), any()); doReturn(regiao).whenever(frete).regiaoVigente(anyOrNull()) } },
            { fora -> if (fora) doThrow(HttpServerErrorException(HttpStatus.GATEWAY_TIMEOUT)).whenever(frete).regiaoVigente(anyOrNull())
                else doReturn(regiao).whenever(frete).regiaoVigente(anyOrNull()) },
        ).forEachIndexed { i, sap ->
            val numero = i + 1
            abertos(2) { pagina(numero) }
            abertos(4) { pagina() }
            sap(true)
            schedule.execute()
            verify(contratos, never()).saveOnly(argThat { U_orderDocEntry == numero })
            verify(pedidos, never()).close("$numero")

            sap(false)
            schedule.execute()
            verify(contratos).saveOnly(argThat { U_orderDocEntry == numero && U_Localidade == 12 && U_RegiaoCode == "R1" })
            verify(pedidos).close("$numero")
        }
    }

    @Test fun `cadastro de frete faltando nao segura o contrato`() {
        abertos(2) { pagina(1) }
        abertos(4) { pagina() }
        doThrow(SituacaoRecusadaException("sem localidade cadastrada")).whenever(frete).localidadeDoEndereco(any(), anyOrNull(), any())
        schedule.execute()
        verify(contratos).saveOnly(argThat { U_orderDocEntry == 1 && U_Localidade == null })
        verify(pedidos).close("1")
    }

    @Test fun `filial que nao pode ser consultada nao impede a outra, e todas as paginas sao lidas`() {
        abertos(2) { throw IllegalStateException("SAP fora") }
        abertos(4) { pagina(4, proxima = "proxima?skip=20") }
        doAnswer { pagina(5) }.whenever(consultas).nextLink("proxima?skip=20")

        schedule.execute()

        listOf("4", "5").forEach { verify(pedidos).close(it) }
        assertTrue(erros().single().contains("filial 2"), erros().toString())
    }
}
