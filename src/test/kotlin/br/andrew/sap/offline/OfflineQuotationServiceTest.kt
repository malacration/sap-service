package br.andrew.sap.offline

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.Quotation
import br.andrew.sap.services.autorizacao.AutorizacaoService
import br.andrew.sap.services.autorizacao.RegraAutorizacaoService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.logistica.LocalidadeService
import br.andrew.sap.services.logistica.RegiaoService
import br.andrew.sap.services.stock.ItemsService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.mockito.kotlin.whenever
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations

class OfflineQuotationServiceTest {

    private val redis = mock<StringRedisTemplate>()
    private val values = mock<ValueOperations<String, String>>()
    private val quotations = mock<QuotationsService>()
    private val items = mock<ItemsService>()
    private val partners = mock<BusinessPartnersService>()
    private val regions = mock<RegiaoService>()
    private val localities = mock<LocalidadeService>()
    private val rules = mock<RegraAutorizacaoService>()
    private val authorizations = mock<AutorizacaoService>()
    private val mapper = JacksonMappers.kotlin()
    private val beans = StaticListableBeanFactory()
    private val trava = TravaContratoVendaFutura(beans.getBeanProvider(StringRedisTemplate::class.java), true)
    private val service = OfflineQuotationService(
        redis,
        mapper,
        quotations,
        items,
        partners,
        regions,
        localities,
        rules,
        authorizations,
        trava,
        false
    ).also {
        it.descontoNoCabecalho = br.andrew.sap.services.documents.DescontoNoCabecalho(
            br.andrew.sap.model.impostos.ImpostosDesonerados(listOf(10), listOf(25), listOf(2)))
    }

    @Test
    fun `repetir transmissionId devolve recibo salvo sem acessar o SAP`() {
        val cached = OfflineQuotationSyncResponse(
            transmissionId = TRANSMISSION_ID,
            localId = "local-1",
            status = OfflineQuotationStatus.CREATED,
            docEntry = 321,
            docNum = "9001"
        )
        whenever(redis.opsForValue()).thenReturn(values)
        whenever(values.get("offline:quotation:result:55:$TRANSMISSION_ID"))
            .thenReturn(mapper.writeValueAsString(cached))

        val response = service.sync(request(), user("55"))

        assertEquals(cached, response)
        verifyNoInteractions(quotations, items, partners, regions, localities, rules, authorizations)
    }

    @Test
    fun `identificador invalido e rejeitado antes de acessar Redis ou SAP`() {
        val invalid = request().copy(transmissionId = "curto")

        assertThrows<IllegalArgumentException> { service.sync(invalid, user("55")) }

        verifyNoInteractions(redis, quotations)
    }

    /** Nada foi enviado antes; [passo] roda na avaliacao, dentro da trava e antes da gravacao. */
    private fun semEnvioAnterior(passo: () -> Unit) {
        whenever(redis.opsForValue()).thenReturn(values)
        whenever(values.setIfAbsent(any(), any(), any<java.time.Duration>())).thenReturn(true)
        val vazio = OData(linkedMapOf("value" to emptyList<Any>()))
        whenever(quotations.get(any<Filter>())).thenReturn(vazio)
        whenever(authorizations.get(any<Filter>())).thenReturn(vazio)
        whenever(rules.avaliar(any())).thenAnswer { passo(); null }
        whenever(quotations.save(any())).thenReturn(OData(linkedMapOf("value" to
            OData().mapper.writeValueAsString(Quotation("CLI001", "2026-08-28", emptyList(), "2").also { it.docEntry = 321 }))))
    }

    private val contratoLido = br.andrew.sap.model.self.vendafutura.Contrato(10, "CLI001", mutableListOf(), 1, "Cliente", 2).also { it.DocEntry = 658 }

    private fun comContrato(contrato: Int?) = request().also { it.quotation.U_venda_futura = contrato }

    @Test
    fun `contrato ocupado por outra operacao recusa a sincronizacao sem gravar`() {
        semEnvioAnterior { }
        trava.executar(658) { assertThrows<ContratoOcupadoException> { service.sync(comContrato(658), user("55")) } }
        verify(quotations, never()).save(any())
        verifyNoInteractions(rules)
        verify(values, never()).set(any(), any(), any<java.time.Duration>())
        // solto o contrato, o mesmo envio pode ser repetido
        assertEquals(OfflineQuotationStatus.CREATED, service.sync(comContrato(658), user("55")).status)
    }

    @Test
    fun `com contrato a trava vale durante a gravacao, sem contrato nao ha trava`() {
        val travado = mutableListOf<Boolean>()
        semEnvioAnterior { travado += trava.ocupado(658) }
        listOf(658, null, 0).forEach { service.sync(comContrato(it), user("55")) }
        assertEquals(listOf(true, false, false), travado)
        verify(quotations, times(3)).save(any())
        assertEquals(false, trava.ocupado(658))
    }

    @Test
    fun `situacao do contrato recusa so aquele envio, nada fica guardado e ele pode ser repetido`() {
        semEnvioAnterior { }
        whenever(authorizations.exigirVendaPermitida(eq(658), any(), any())).thenThrow(SituacaoRecusadaException("vencido"))
        assertThrows<SituacaoRecusadaException> { service.sync(comContrato(658), user("55")) }
        verify(quotations, never()).save(any())
        verify(values, never()).set(any(), any(), any<java.time.Duration>())

        // outro contrato e venda comum seguem
        listOf(659, null).forEach { assertEquals(OfflineQuotationStatus.CREATED, service.sync(comContrato(it), user("55")).status) }
        org.mockito.kotlin.doReturn(contratoLido).whenever(authorizations).exigirVendaPermitida(eq(658), any(), any())
        assertEquals(OfflineQuotationStatus.CREATED, service.sync(comContrato(658), user("55")).status)
        verify(authorizations, times(3)).exigirVendaPermitida(any(), any(), any())
    }

    @Test
    fun `o contrato e reaberto logo antes de gravar a cotacao, e nao quando ela fica retida ou e recusada`() {
        semEnvioAnterior { }
        whenever(authorizations.exigirVendaPermitida(eq(658), any(), any())).thenReturn(contratoLido)
        whenever(rules.avaliar(any())).thenReturn("X")
        whenever(authorizations.criar(any(), any(), any(), any(), any())).thenReturn(
            br.andrew.sap.model.sistema.Autorizacao("COTACAO", "X", "CLI001", "{}").also { it.Code = 12 })
        assertEquals(OfflineQuotationStatus.PENDING_AUTHORIZATION, service.sync(comContrato(658), user("55")).status)
        assertThrows<SituacaoRecusadaException> { service.sync(comContrato(658).also { it.quotation.discountPercent = 5.0 }, user("55")) }
        verify(authorizations, never()).reabrirContrato(any(), any())

        whenever(rules.avaliar(any())).thenReturn(null)
        service.sync(comContrato(658), user("55"))
        org.mockito.kotlin.inOrder(authorizations, quotations) {
            verify(authorizations).reabrirContrato(eq(contratoLido), any())
            verify(quotations).save(any())
        }
    }

    @Test
    fun `trava perdida durante a reabertura do contrato nao grava a cotacao`() {
        semEnvioAnterior { }
        var dono: String? = null
        val valoresTrava = mock<ValueOperations<String, String>>()
        val redisTrava = mock<StringRedisTemplate>()
        whenever(redisTrava.opsForValue()).thenReturn(valoresTrava)
        whenever(valoresTrava.setIfAbsent(any(), any(), any<java.time.Duration>())).thenAnswer { dono = it.getArgument(1); true }
        whenever(valoresTrava.get(any())).thenAnswer { dono }
        beans.addBean("redisTrava", redisTrava)
        whenever(authorizations.exigirVendaPermitida(eq(658), any(), any())).thenReturn(contratoLido)
        whenever(authorizations.reabrirContrato(any(), any())).thenAnswer { dono = "outra operacao"; Unit }

        assertThrows<ContratoOcupadoException> { service.sync(comContrato(658), user("55")) }

        verify(authorizations).reabrirContrato(eq(contratoLido), any())
        verify(quotations, never()).save(any())
        verify(values, never()).set(any(), any(), any<java.time.Duration>())
    }

    @Test
    fun `desconto no cabecalho recusa so aquele envio, sem gravar nem guardar`() {
        semEnvioAnterior { }
        assertThrows<SituacaoRecusadaException> { service.sync(request().also { it.quotation.discountPercent = 5.0 }, user("55")) }
        verify(quotations, never()).save(any())
        verifyNoInteractions(rules)
        verify(values, never()).set(any(), any(), any<java.time.Duration>())
        assertEquals(OfflineQuotationStatus.CREATED, service.sync(request(), user("55")).status)
    }

    private fun request() = OfflineQuotationSyncRequest(
        transmissionId = TRANSMISSION_ID,
        localId = "local-1",
        catalogId = "catalog-1",
        createdOfflineAt = null,
        quotation = Quotation("CLI001", "2026-08-28", emptyList(), "2")
    )

    private fun user(id: String) = User(
        id = id,
        _name = "Vendedor $id",
        origin = UserOriginEnum.SalePerson,
        userName = "vendedor$id",
        bussinesPlace = listOf(2)
    )

    companion object {
        private const val TRANSMISSION_ID = "offline-transmission-0001"
    }
}
