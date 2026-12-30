package br.andrew.sap.services.comercial

import br.andrew.sap.services.structs.QuerysServices
import br.andrew.sap.services.structs.UserFieldsMDService
import br.andrew.sap.services.structs.UserObjectsMDService
import br.andrew.sap.services.structs.UserTablesMDService
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class DiagnosticoObjetosVendaFuturaTest {
    @Test
    fun `falhas isoladas nao impedem verificacao dos demais objetos`() {
        val fields = mock<UserFieldsMDService>()
        val tables = mock<UserTablesMDService>()
        val objects = mock<UserObjectsMDService>()
        val views = mock<QuerysServices>()
        whenever(fields.get(any<br.andrew.sap.infrastructure.odata.Filter>())).thenThrow(IllegalStateException("offline"))
        whenever(tables.get(any<br.andrew.sap.infrastructure.odata.Filter>())).thenThrow(IllegalStateException("offline"))
        whenever(objects.get(any<br.andrew.sap.infrastructure.odata.Filter>())).thenThrow(IllegalStateException("offline"))
        whenever(views.getById(any<String>())).thenThrow(IllegalStateException("offline"))
        assertDoesNotThrow { DiagnosticoObjetosVendaFutura(fields, tables, objects, views).verificar() }
        verify(views, times(DiagnosticoObjetosVendaFutura.nomesDasViews().size)).getById(any<String>())
        verify(fields, times(DiagnosticoObjetosVendaFutura.CAMPOS.size)).get(any<br.andrew.sap.infrastructure.odata.Filter>())
        verify(tables, times(3)).get(any<br.andrew.sap.infrastructure.odata.Filter>())
        verify(objects, times(3)).get(any<br.andrew.sap.infrastructure.odata.Filter>())
    }

    @Test
    fun `view ausente no SAP e registrada como erro`() {
        val views = mock<QuerysServices>()
        val ausente = "cliente-em-atraso-venda-futura-v2.sql"
        assertTrue(ausente in DiagnosticoObjetosVendaFutura.nomesDasViews())
        whenever(views.getById("'$ausente'")).thenAnswer {
            throw br.andrew.sap.model.exceptions.NotFoundException(br.andrew.sap.infrastructure.odata.OData().mapper.readValue(
                """{"error":{"code":"-2028","message":{"lang":"en-us","value":"No matching records found (ODBC -2028)"}}}""",
                br.andrew.sap.model.sap.sistema.SapError::class.java))
        }
        val logger = org.slf4j.LoggerFactory.getLogger(DiagnosticoObjetosVendaFutura::class.java) as ch.qos.logback.classic.Logger
        val registros = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(registros)
        try {
            DiagnosticoObjetosVendaFutura(mock(), mock(), mock(), views).verificar()
        } finally { logger.detachAppender(registros) }
        val erro = registros.list.single { "objetos SAP ausentes" in it.formattedMessage }
        assertEquals(ch.qos.logback.classic.Level.ERROR, erro.level)
        assertTrue("view $ausente" in erro.formattedMessage, erro.formattedMessage)
        assertEquals(1, Regex("view ").findAll(erro.formattedMessage).count())
    }

    @Test
    fun `catalogo inclui rastreio e metadados financeiros`() {
        val campos = DiagnosticoObjetosVendaFutura.CAMPOS
        assertEquals(16, campos.count { it.second.startsWith("portal_") })
        assertTrue(campos.containsAll(listOf("OINV" to "operacao_portal", "ORIN" to "operacao_portal",
            "OINV" to "vf_contexto", "ORIN" to "vf_contexto", "OINV" to "lib_desconto",
            "OINV" to "vencimento_original", "@AR_CF_LINHA" to "idTabela",
            "@AR_CONTRATO_FUTURO" to "tipoFrete", "@TRAVA_REGRA" to "Papel")))
    }
    @Test
    fun `evento pronto nao espera consulta bloqueada`() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val fields = mock<UserFieldsMDService>()
        val tables = mock<UserTablesMDService>()
        val objects = mock<UserObjectsMDService>()
        val views = mock<QuerysServices>()
        whenever(fields.get(any<br.andrew.sap.infrastructure.odata.Filter>())).thenAnswer {
            started.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            throw IllegalStateException("offline")
        }
        val diagnostic = DiagnosticoObjetosVendaFutura(fields, tables, objects, views)
        try {
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(1)) { diagnostic.iniciar() }
            assertTrue(started.await(1, java.util.concurrent.TimeUnit.SECONDS))
        } finally { release.countDown() }
    }

    @Test
    fun `cliente diagnostico encerra leitura de servidor que nao responde`() {
        val server = java.net.ServerSocket(0)
        val worker = Thread {
            server.accept().use { socket ->
                socket.getInputStream().read()
                Thread.sleep(1000)
            }
        }.apply { isDaemon = true; start() }
        try {
            val rest = br.andrew.sap.infrastructure.configurations.RestTemplateConfig().diagnosticoRestTemplate(
                java.time.Duration.ofMillis(250), java.time.Duration.ofMillis(250))
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2)) {
                assertThrows<org.springframework.web.client.ResourceAccessException> {
                    rest.getForObject("http://127.0.0.1:${server.localPort}/", String::class.java)
                }
            }
        } finally { server.close(); worker.join(2000) }
    }

}
