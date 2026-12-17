package br.andrew.sap.model.self.vendafutura

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.entity.DbType
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.SondaCamposNovosVendaFutura
import br.andrew.sap.services.structs.UserFieldsMDService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.spy
import org.mockito.kotlin.whenever

/**
 * U_tipoFrete, U_idTabela (linha do contrato) e U_vencimento_original nao existiam no SAP de producao em
 * 2026-12-17 (HANA 260). Enquanto nao forem confirmados, nenhuma gravacao pode manda-los.
 */
class CamposNovosVendaFuturaTest {

    private val mapper = JacksonMappers.kotlin()

    @BeforeEach
    fun exigir() {
        CamposNovosVendaFutura.reiniciar()
        CamposNovosVendaFutura.exigirConfirmacao()
    }

    @AfterEach
    fun limpar() = CamposNovosVendaFutura.reiniciar()

    @Test
    fun `sem a sonda no ar nada e filtrado`() {
        CamposNovosVendaFutura.reiniciar()
        val c = mapper.writeValueAsString(contrato())
        assertTrue(c.contains("\"U_tipoFrete\":\"ENTREGA\"") && c.contains("\"U_idTabela\":3"), c)
        assertTrue(mapper.writeValueAsString(boleto()).contains("U_vencimento_original"))
    }

    private fun contrato() =
        Contrato(79769, "C0001", mutableListOf(Item("A", "", 1.0, 1.0, 1.0, 0.0, 0.0, "SC").also { it.U_idTabela = 3 }),
            7, "Cliente", 2, 10.0).also { it.U_tipoFrete = TipoFrete.ENTREGA.name }

    private fun boleto() = OrderSales("C0001", "2026-12-17", listOf()).also { it.U_vencimento_original = "2026-12-06" }

    @Test
    fun `campo nao confirmado sai do JSON de contrato, linha e documento`() {
        val c = mapper.writeValueAsString(contrato())
        assertFalse(c.contains("U_tipoFrete"), c)
        assertFalse(c.contains("U_idTabela"), c)
        assertTrue(c.contains("U_valorFrete"), "o resto do contrato continua indo")
        val b = mapper.writeValueAsString(boleto())
        assertFalse(b.contains("U_vencimento_original"), b)
    }

    @Test
    fun `campo confirmado volta ao JSON, cada um independente`() {
        CamposNovosVendaFutura.ativar(CampoNovoVendaFutura.TIPO_FRETE)
        val c = mapper.writeValueAsString(contrato())
        assertTrue(c.contains("\"U_tipoFrete\":\"ENTREGA\""), c)
        assertFalse(c.contains("U_idTabela"), c)

        CamposNovosVendaFutura.ativar(CampoNovoVendaFutura.ID_TABELA_LINHA)
        CamposNovosVendaFutura.ativar(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL)
        assertTrue(mapper.writeValueAsString(contrato()).contains("\"U_idTabela\":3"))
        assertTrue(mapper.writeValueAsString(boleto()).contains("\"U_vencimento_original\":\"2026-12-06\""))
    }

    @Test
    fun `confirmado mas nulo ou vazio continua fora, como o NON_EMPTY`() {
        CampoNovoVendaFutura.entries.forEach { CamposNovosVendaFutura.ativar(it) }
        val c = mapper.writeValueAsString(contrato().also { it.U_tipoFrete = null; it.itens.single().U_idTabela = null })
        assertFalse(c.contains("U_tipoFrete") || c.contains("U_idTabela"), c)
        assertFalse(mapper.writeValueAsString(boleto().also { it.U_vencimento_original = "" }).contains("U_vencimento_original"))
    }

    @Test
    fun `leitura do SAP continua preenchendo o campo`() {
        val lido = mapper.readValue("""{"U_orderDocEntry":1,"U_cardCode":"C","AR_CF_LINHACollection":[],"U_vendedor":1,
            "U_cardName":"N","U_filial":2,"U_tipoFrete":"RETIRADA"}""", Contrato::class.java)
        assertEquals("RETIRADA", lido.U_tipoFrete)
    }

    private fun campoExiste(existe: Boolean): UserFieldsMDService = mock<UserFieldsMDService>().also {
        val campo = mapper.writeValueAsString(FieldMd("tipoFrete", "Tipo de Frete", "@AR_CONTRATO_FUTURO", DbType.db_Alpha))
        whenever(it.get(any<Filter>())).doReturn(OData(linkedMapOf("value" to if (existe) "[$campo]" else "[]")))
    }

    private fun sonda(fields: UserFieldsMDService, serviceLayer: (String, String) -> Boolean) =
        SondaCamposNovosVendaFutura(fields, SapEnvrioment("http://sl", "integracao", "x", "BASE"), mock(), mock())
            .also { it.reconhecidoNoServiceLayer = serviceLayer }

    @Test
    fun `sonda liga so com o campo no UserFieldsMD e reconhecido pelo Service Layer`() {
        val consultados = mutableListOf<Pair<String, String>>()
        sonda(campoExiste(true)) { e, p -> consultados += e to p; true }.verificar()
        assertTrue(CampoNovoVendaFutura.entries.all { CamposNovosVendaFutura.ativo(it) })
        assertEquals(listOf("AR_CONTRATO_FUTURO" to "U_tipoFrete", "DownPayments" to "U_vencimento_original"), consultados,
            "linha de UDO nao tem \$select: fica so no UserFieldsMD")
    }

    @Test
    fun `sonda nao liga sem o campo, com metadado velho no Service Layer ou com falha`() {
        sonda(campoExiste(false)) { _, _ -> true }.verificar()
        assertTrue(CamposNovosVendaFutura.pendentes().size == 3)

        sonda(campoExiste(true)) { _, _ -> false }.verificar()
        assertEquals(listOf(CampoNovoVendaFutura.TIPO_FRETE, CampoNovoVendaFutura.VENCIMENTO_ORIGINAL), CamposNovosVendaFutura.pendentes())

        CamposNovosVendaFutura.reiniciar()
        sonda(campoExiste(true)) { _, _ -> throw IllegalStateException("SL fora") }.verificar()
        assertEquals(listOf(CampoNovoVendaFutura.TIPO_FRETE, CampoNovoVendaFutura.VENCIMENTO_ORIGINAL), CamposNovosVendaFutura.pendentes(),
            "falha conta como nao confirmado e nao derruba os outros")
    }

    @Test
    fun `saveOnly devolve o tipo calculado quando o SAP responde sem ele`() {
        val service = spy(ContratoVendaFuturaService(mock(), mock(), mock(), SapEnvrioment("http://sl", "u", "x", "BASE"), mock()))
        val semTipo = """{"DocEntry":900,"U_orderDocEntry":79769,"U_cardCode":"C0001","AR_CF_LINHACollection":[],
            "U_vendedor":7,"U_cardName":"Cliente","U_filial":2}"""
        doReturn(OData(linkedMapOf("value" to "[]"))).whenever(service).get(any<Filter>())
        doReturn(OData(linkedMapOf("value" to semTipo))).whenever(service).save(any())
        val salvo = service.saveOnly(contrato().also { it.U_tipoFrete = TipoFrete.RETIRADA.name })
        assertEquals(900, salvo.DocEntry)
        assertEquals("RETIRADA", salvo.U_tipoFrete)
    }
}
