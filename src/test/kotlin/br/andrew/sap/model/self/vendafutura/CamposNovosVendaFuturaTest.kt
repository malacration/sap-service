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
import br.andrew.sap.model.sap.sistema.Session
import br.andrew.sap.services.security.AuthService
import org.junit.jupiter.api.AfterEach
import org.springframework.http.RequestEntity
import org.springframework.http.ResponseEntity
import org.springframework.web.client.RestTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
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

    private fun sonda(fields: UserFieldsMDService, serviceLayer: (CampoNovoVendaFutura) -> Boolean) =
        SondaCamposNovosVendaFutura(fields, SapEnvrioment("http://sl", "integracao", "x", "BASE"), mock(), mock())
            .also { it.reconhecidoNoServiceLayer = serviceLayer }

    @Test
    fun `sonda liga so com o campo no UserFieldsMD e reconhecido pelo Service Layer`() {
        val consultados = mutableListOf<CampoNovoVendaFutura>()
        sonda(campoExiste(true)) { consultados += it; true }.verificar()
        assertTrue(CampoNovoVendaFutura.entries.all { CamposNovosVendaFutura.ativo(it) })
        assertEquals(CampoNovoVendaFutura.entries.toList(), consultados, "todo campo, inclusive o de linha, passa pelo Service Layer")
    }

    @Test
    fun `sonda nao liga sem o campo, com metadado velho no Service Layer ou com falha`() {
        assertFalse(CamposNovosVendaFutura.ausenteNoBanco(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL), "desconhecido nao e ausente")
        sonda(campoExiste(false)) { true }.verificar()
        assertTrue(CamposNovosVendaFutura.pendentes().size == 3)
        assertTrue(CampoNovoVendaFutura.entries.all { CamposNovosVendaFutura.ausenteNoBanco(it) }, "UserFieldsMD vazio = coluna ausente")

        sonda(campoExiste(true)) { false }.verificar()
        assertFalse(CamposNovosVendaFutura.ausenteNoBanco(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL), "achou no UserFieldsMD")
        assertEquals(CampoNovoVendaFutura.entries.toList(), CamposNovosVendaFutura.pendentes(),
            "campo no UserFieldsMD com metadado velho, inclusive o de linha, continua desligado")

        sonda(campoExiste(true)) { it != CampoNovoVendaFutura.ID_TABELA_LINHA }.verificar()
        assertEquals(listOf(CampoNovoVendaFutura.ID_TABELA_LINHA), CamposNovosVendaFutura.pendentes(),
            "U_idTabela no UserFieldsMD mas linha do UDO ainda sem a propriedade")

        CamposNovosVendaFutura.reiniciar()
        CamposNovosVendaFutura.exigirConfirmacao()
        sonda(campoExiste(true)) { throw IllegalStateException("SL fora") }.verificar()
        assertEquals(CampoNovoVendaFutura.entries.toList(), CamposNovosVendaFutura.pendentes(),
            "falha conta como nao confirmado e nao derruba os outros")
    }

    /** A sonda de verdade, com o RestTemplate respondendo o que o Service Layer devolveria. */
    private fun sondaReal(respostas: (String) -> String): Pair<SondaCamposNovosVendaFutura, MutableList<String>> {
        val urls = mutableListOf<String>()
        val rest = mock<RestTemplate>()
        whenever(rest.exchange(any<RequestEntity<*>>(), eq(String::class.java))).thenAnswer {
            val pedido = it.getArgument<RequestEntity<*>>(0)
            val url = (pedido as? RequestEntity.UriTemplateRequestEntity<*>)?.uriTemplate ?: pedido.url.toString()
            urls += url
            ResponseEntity.ok(respostas(url))
        }
        val auth = mock<AuthService>()
        whenever(auth.executeWithValidSession<Any?>(any(), any())).thenAnswer {
            it.getArgument<(Session) -> Any?>(1).invoke(Session("s", "v", 30))
        }
        return SondaCamposNovosVendaFutura(campoExiste(true), SapEnvrioment("http://sl", "integracao", "x", "BASE"), rest, auth) to urls
    }

    @Test
    fun `campo de linha so liga quando uma linha do contrato lido traz a propriedade`() {
        val linhaVelha = """{"value":[{"DocEntry":658,"U_tipoFrete":null,"AR_CF_LINHACollection":[{"LineId":0,"U_itemCode":"A"}]}]}"""
        val (velha, urls) = sondaReal { linhaVelha }
        assertFalse(velha.disponivel(CampoNovoVendaFutura.ID_TABELA_LINHA), "UserFieldsMD sozinho nao basta")
        assertTrue(urls.single().endsWith("/b1s/v1/AR_CONTRATO_FUTURO?\$top=1"), urls.toString())

        val (semContrato, _) = sondaReal { """{"value":[]}""" }
        assertFalse(semContrato.disponivel(CampoNovoVendaFutura.ID_TABELA_LINHA), "sem linha para conferir: fail-closed")

        val (nova, _) = sondaReal { """{"value":[{"DocEntry":658,"AR_CF_LINHACollection":[{"LineId":0,"U_idTabela":null}]}]}""" }
        assertTrue(nova.disponivel(CampoNovoVendaFutura.ID_TABELA_LINHA), "chave presente, mesmo nula")

        val (cabecalho, urlsCabecalho) = sondaReal { """{"value":[]}""" }
        assertTrue(cabecalho.disponivel(CampoNovoVendaFutura.TIPO_FRETE), "cabecalho: o \$select respondeu 200")
        assertTrue(urlsCabecalho.single().endsWith("/b1s/v1/AR_CONTRATO_FUTURO?\$select=DocEntry,U_tipoFrete&\$top=1"), urlsCabecalho.toString())
    }

    @Test
    fun `evidencia do contrato vem da chave devolvida pelo Service Layer`() {
        val completo = """{"DocEntry":658,"U_tipoFrete":"ENTREGA","AR_CF_LINHACollection":[{"LineId":0,"U_idTabela":3}]}"""
        assertEquals(setOf(CampoNovoVendaFutura.TIPO_FRETE, CampoNovoVendaFutura.ID_TABELA_LINHA),
            CamposNovosVendaFutura.evidenciasDoContrato(completo))
        assertEquals(setOf(CampoNovoVendaFutura.TIPO_FRETE, CampoNovoVendaFutura.ID_TABELA_LINHA),
            CamposNovosVendaFutura.evidenciasDoContrato(OData(linkedMapOf("value" to "[$completo]"))), "lista em texto, como o OData guarda")
        assertEquals(setOf(CampoNovoVendaFutura.TIPO_FRETE),
            CamposNovosVendaFutura.evidenciasDoContrato("""{"U_tipoFrete":null,"AR_CF_LINHACollection":[{"LineId":0}]}"""))
        assertEquals(emptySet<CampoNovoVendaFutura>(), CamposNovosVendaFutura.evidenciasDoContrato("""{"DocEntry":1}"""))
        assertEquals(emptySet<CampoNovoVendaFutura>(), CamposNovosVendaFutura.evidenciasDoContrato("nao e json"))
        assertEquals(emptySet<CampoNovoVendaFutura>(), CamposNovosVendaFutura.evidenciasDoContrato(null))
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
