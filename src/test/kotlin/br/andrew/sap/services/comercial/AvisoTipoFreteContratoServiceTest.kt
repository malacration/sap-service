package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.TipoFrete
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.cadastro.SalesPersonsService
import br.andrew.sap.services.integracao.From
import br.andrew.sap.services.integracao.MailService
import br.andrew.sap.services.integracao.MyMailMessage
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.OdbcException
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.odbc.SqlResource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class AvisoTipoFreteContratoServiceTest {

    private val vendedores = mock<SalesPersonsService>()
    private val mail = mock<MailService>()
    private val odbc = mock<OdbcClient>()
    private val service = AvisoTipoFreteContratoService(vendedores, mail, odbc,
        SapEnvrioment("http://sl", "integracao", "x", "BASE"))

    private fun contrato(tipo: TipoFrete, frete: Double) =
        Contrato(79769, "C0001", mutableListOf(Item("A", "", 1.0, 1.0, 1.0, 0.0, 0.0, "SC")), 7, "Cliente Fulano", 2, frete).also {
            it.DocEntry = 700; it.U_tipoFrete = tipo.name
        }

    private fun vendedorComEmail(email: String?) {
        val json = """{"SalesEmployeeCode":7,"SalesEmployeeName":"Vendedor","Email":${email?.let { "\"$it\"" } ?: "null"},"Active":"tYES"}"""
        whenever(vendedores.getById(7)).doReturn(OData(linkedMapOf("value" to json)))
    }

    private fun usuarioDoPedido(vararg linhas: Map<String, Any?>) {
        whenever(odbc.consultar(any(), eq(mapOf("pedido" to 79769, "usuarioTecnico0" to "INTEGRACAO", "usuarioTecnico1" to "MANAGER")), any())).doReturn(QueryResponse(rows = linhas.toList()))
    }

    private fun usuarioComEmail(email: String?) = usuarioDoPedido(mapOf("Usuario" to "fulano", "Email" to email))

    private fun enviado(): MyMailMessage {
        val msg = argumentCaptor<MyMailMessage>()
        verify(mail, times(1)).sendEmail(msg.capture(), any())
        return msg.firstValue
    }

    @Test
    fun `os tres casos de inconsistencia`() {
        assertNotNull(service.inconsistencia(TipoFrete.ENTREGA, 0.0))
        assertNotNull(service.inconsistencia(TipoFrete.RETIRADA, 10.0))
        assertNotNull(service.inconsistencia(TipoFrete.INDEFINIDO, 10.0))
        assertNull(service.inconsistencia(TipoFrete.ENTREGA, 10.0))
        assertNull(service.inconsistencia(TipoFrete.RETIRADA, 0.0))
    }

    @Test
    fun `entrega sem frete avisa uma vez a ultima pessoa do pedido com o vendedor em copia, sem dado do cliente`() {
        usuarioComEmail(" usuario@empresa.com.br ")
        vendedorComEmail("vendedor@empresa.com.br")
        service.avisar(contrato(TipoFrete.ENTREGA, 0.0))
        service.avisar(contrato(TipoFrete.ENTREGA, 0.0))

        val msg = enviado()
        assertEquals("usuario@empresa.com.br", msg.to.single().email)
        assertEquals("vendedor@empresa.com.br", msg.cc.single().email)
        assertEquals(From.COMERCIAL, msg.from)
        assertFalse(msg.body.contains("Fulano"))
        assertFalse(msg.body.contains("C0001"))
    }

    @Test
    fun `consulta olha pedido e historico, ignora os usuarios tecnicos e pega a versao mais nova`() {
        val sql = SqlResource.carregar("odbc/pedido-ultimo-usuario-humano.sql")
        assertTrue(sql.contains("""IFNULL(pedido."UserSign2", pedido."UserSign")"""))
        assertTrue(sql.contains("""IFNULL(historico."UserSign2", historico."UserSign")"""))
        assertTrue(sql.contains("""historico."ObjType" = '17'"""))
        assertTrue(sql.contains("""UPPER(usuario."USER_CODE") NOT IN (:usuariosTecnicos)"""))
        assertTrue(sql.contains("""ORDER BY versao."Atual" DESC, versao."Versao" DESC"""))
    }

    @Test
    fun `vendedor sem e-mail nao impede o aviso ao usuario`() {
        usuarioComEmail("usuario@empresa.com.br")
        vendedorComEmail(null)
        service.avisar(contrato(TipoFrete.RETIRADA, 10.0))
        assertTrue(enviado().cc.isEmpty())
    }

    @Test
    fun `vendedor com o mesmo e-mail do usuario nao vai em copia`() {
        usuarioComEmail("vendedor@empresa.com.br")
        vendedorComEmail("Vendedor@empresa.com.br")
        service.avisar(contrato(TipoFrete.RETIRADA, 10.0))
        assertTrue(enviado().cc.isEmpty())
    }

    @Test
    fun `contrato coerente nao avisa`() {
        service.avisar(contrato(TipoFrete.ENTREGA, 100.0))
        verify(mail, never()).sendEmail(any(), any())
    }

    @Test
    fun `pedido so do portal avisa o vendedor como destinatario principal`() {
        usuarioDoPedido()
        vendedorComEmail("vendedor@empresa.com.br")
        service.avisar(contrato(TipoFrete.RETIRADA, 10.0))
        val msg = enviado()
        assertEquals("vendedor@empresa.com.br", msg.to.single().email)
        assertTrue(msg.cc.isEmpty())
    }

    @Test
    fun `usuario sem e-mail valido cai no vendedor`() {
        vendedorComEmail("vendedor@empresa.com.br")
        listOf(null, "  ", "sem-arroba", "com espaco@empresa.com.br").forEach { email ->
            usuarioComEmail(email)
            val destinatario = service.resolverDestinatarioAviso(contrato(TipoFrete.RETIRADA, 10.0))
            assertEquals("vendedor@empresa.com.br", destinatario?.para?.email)
            assertEquals(0, destinatario?.copia?.size)
        }
    }

    @Test
    fun `falha na consulta do usuario cai no vendedor`() {
        whenever(odbc.consultar(any(), any(), any())).thenThrow(OdbcException("erro_odbc", "fora do ar"))
        vendedorComEmail("vendedor@empresa.com.br")
        service.avisar(contrato(TipoFrete.RETIRADA, 10.0))
        assertEquals("vendedor@empresa.com.br", enviado().to.single().email)
    }

    @Test
    fun `sem e-mail do usuario nem do vendedor so registra em log`() {
        usuarioComEmail(null)
        vendedorComEmail(null)
        service.avisar(contrato(TipoFrete.RETIRADA, 10.0))
        verify(mail, never()).sendEmail(any(), any())
    }

    @Test
    fun `falha no envio nao propaga`() {
        usuarioComEmail("vendedor@empresa.com.br")
        whenever(mail.sendEmail(any(), any())).thenThrow(RuntimeException("smtp fora"))
        service.avisar(contrato(TipoFrete.INDEFINIDO, 0.0))
    }

    @Test
    fun `usuarios tecnicos padrao sao o de integracao e o manager, sempre com o de integracao`() {
        assertEquals(listOf("INTEGRACAO", "MANAGER"), service.usuariosTecnicos)
        val configurado = AvisoTipoFreteContratoService(vendedores, mail, odbc,
            SapEnvrioment("http://sl", "integracao", "x", "BASE"), " manager, Secador.SN ,,integracao ")
        assertEquals(listOf("INTEGRACAO", "MANAGER", "SECADOR.SN"), configurado.usuariosTecnicos)
        val vazio = AvisoTipoFreteContratoService(vendedores, mail, odbc,
            SapEnvrioment("http://sl", "integracao", "x", "BASE"), "")
        assertEquals(listOf("INTEGRACAO"), vazio.usuariosTecnicos)
    }

    @Test
    fun `usuarios tecnicos viram um bind por usuario, nunca texto na query`() {
        val malicioso = AvisoTipoFreteContratoService(vendedores, mail, odbc,
            SapEnvrioment("http://sl", "integracao", "x", "BASE"), "x') OR 1=1 OR ('")
        val (sql, params) = malicioso.consultaUltimoUsuarioHumano(79769)
        assertTrue(sql.contains("NOT IN (:usuarioTecnico0, :usuarioTecnico1)"), sql)
        assertFalse(sql.contains("OR 1=1"))
        assertFalse(sql.contains(":usuariosTecnicos"))
        assertEquals(mapOf("pedido" to 79769, "usuarioTecnico0" to "INTEGRACAO", "usuarioTecnico1" to "X') OR 1=1 OR ('"), params)
    }

    @Test
    fun `lista vazia de usuarios tecnicos nunca gera NOT IN vazio`() {
        val semNenhum = AvisoTipoFreteContratoService(vendedores, mail, odbc,
            SapEnvrioment("http://sl", "  ", "x", "BASE"), " , ")
        assertTrue(semNenhum.usuariosTecnicos.isEmpty())
        val (sql, params) = semNenhum.consultaUltimoUsuarioHumano(79769)
        assertTrue(sql.contains("NOT IN (:usuarioTecnico0)"), sql)
        assertFalse(Regex("NOT IN \\(\\s*\\)").containsMatchIn(sql), sql)
        assertEquals(mapOf("pedido" to 79769, "usuarioTecnico0" to ""), params)
    }

    @Test
    fun `historico do pedido compara ObjType como texto`() {
        val (sql, _) = service.consultaUltimoUsuarioHumano(79769)
        assertTrue(sql.contains("historico.\"ObjType\" = '17'"), sql)
        assertFalse(sql.contains("--"))
    }

    private fun pedidoNoPortal(email: String?, em: String?) {
        val pedidos = mock<br.andrew.sap.services.documents.OrdersService>()
        val campos = listOfNotNull("\"U_portal_alterado_por\":\"12345678900\"",
            email?.let { "\"U_portal_alterado_email\":\"$it\"" }, em?.let { "\"U_portal_alterado_em\":\"$it\"" })
        whenever(pedidos.getById(79769)).doReturn(OData(linkedMapOf("value" to "{${campos.joinToString(",")}}")))
        service.pedidos = pedidos
    }

    private fun usuarioSapEm(email: String, data: String?, hora: Any?) =
        usuarioDoPedido(mapOf("Usuario" to "fulano", "Email" to email, "Data" to data, "Hora" to hora))

    @Test
    fun `alteracao pelo portal mais nova que a do SAP manda para o usuario do portal`() {
        pedidoNoPortal("portal@empresa.com.br", "2026-12-17T10:00:00")
        usuarioSapEm("sap@empresa.com.br", "2026-12-17 00:00:00.000000000", 93015)
        vendedorComEmail("vendedor@empresa.com.br")
        val destino = service.resolverDestinatarioAviso(contrato(TipoFrete.RETIRADA, 10.0))!!
        assertEquals("portal@empresa.com.br", destino.para.email)
        assertEquals("vendedor@empresa.com.br", destino.copia.single().email)
    }

    @Test
    fun `alteracao no SAP mais nova que a do portal manda para o usuario do SAP`() {
        pedidoNoPortal("portal@empresa.com.br", "2026-12-17T10:00:00")
        usuarioSapEm("sap@empresa.com.br", "2026-12-17", "100001")
        vendedorComEmail(null)
        assertEquals("sap@empresa.com.br", service.resolverDestinatarioAviso(contrato(TipoFrete.RETIRADA, 10.0))!!.para.email)
    }

    @Test
    fun `mais novo sem e-mail cai no outro, e pedido antigo sem campo do portal segue a cadeia de antes`() {
        pedidoNoPortal(null, "2026-12-18T10:00:00")
        usuarioSapEm("sap@empresa.com.br", "2026-12-17", 100001)
        vendedorComEmail(null)
        assertEquals("sap@empresa.com.br", service.resolverDestinatarioAviso(contrato(TipoFrete.RETIRADA, 10.0))!!.para.email)

        val antigo = mock<br.andrew.sap.services.documents.OrdersService>()
        whenever(antigo.getById(79769)).doReturn(OData(linkedMapOf("value" to "{\"DocEntry\":79769}")))
        service.pedidos = antigo
        assertEquals("sap@empresa.com.br", service.resolverDestinatarioAviso(contrato(TipoFrete.RETIRADA, 10.0))!!.para.email)
    }

    @Test
    fun `so o portal alterou (nenhuma pessoa no SAP) manda para o usuario do portal, e falha ao ler o pedido nao impede o aviso`() {
        pedidoNoPortal("portal@empresa.com.br", "2026-12-17T10:00:00")
        usuarioDoPedido()
        vendedorComEmail("vendedor@empresa.com.br")
        assertEquals("portal@empresa.com.br", service.resolverDestinatarioAviso(contrato(TipoFrete.RETIRADA, 10.0))!!.para.email)

        val quebrado = mock<br.andrew.sap.services.documents.OrdersService>()
        whenever(quebrado.getById(79769)).thenThrow(RuntimeException("SL fora"))
        service.pedidos = quebrado
        assertEquals("vendedor@empresa.com.br", service.resolverDestinatarioAviso(contrato(TipoFrete.RETIRADA, 10.0))!!.para.email)
    }

    @Test
    fun `data e hora da versao do SAP`() {
        assertEquals(java.time.LocalDateTime.of(2026, 12, 17, 9, 30, 15), AvisoTipoFreteContratoService.momentoSap("2026-12-17 00:00:00.000", 93015))
        assertEquals(java.time.LocalDateTime.of(2026, 12, 17, 0, 0), AvisoTipoFreteContratoService.momentoSap("2026-12-17", null))
        assertEquals(java.time.LocalDateTime.of(2026, 12, 17, 23, 59, 59), AvisoTipoFreteContratoService.momentoSap("2026-12-17", "235959.0"))
        assertEquals(java.time.LocalDateTime.of(2026, 12, 17, 0, 0), AvisoTipoFreteContratoService.momentoSap("2026-12-17", 999999))
        assertNull(AvisoTipoFreteContratoService.momentoSap(null, 1))
    }

    @Test
    fun `consulta devolve a data e a hora da versao`() {
        val sql = SqlResource.carregar("odbc/pedido-ultimo-usuario-humano.sql")
        assertTrue(sql.contains("""pedido."UpdateTS" AS "Hora""""))
        assertTrue(sql.contains("""historico."UpdateDate" AS "Data""""))
    }
}
