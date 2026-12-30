package br.andrew.sap.controllers.sistema

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.RegrasArquivoService
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.slf4j.LoggerFactory
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.http.MediaType
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/** POST /nextlink levava qualquer endereco ao SAP com o login do portal: agora recusa tudo e so anota quem chamou. */
class ProximaPaginaGenericaTest {
    private val mvc = MockMvcBuilders.standaloneSetup(IndexController(mock(), mock(), mock(), mock(), mock()))
        .setMessageConverters(StringHttpMessageConverter(Charsets.UTF_8), JacksonMappers.springHttpConverter()).build()
    private fun usuario(papel: String) = User("7", "Ana", UserOriginEnum.SalePerson, "ana", "", "", listOf(2), listOf(papel))

    @Test fun `recusa qualquer endereco e anota o login e so o nome da consulta`() {
        val log = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(IndexController::class.java) as Logger
        logger.addAppender(log)
        try {
            listOf("SQLQueries('contas-receber.sql')/List?cardCode='CLI0001'&\$skip=20" to "contas-receber.sql", "BusinessPartners('CLI0001')" to "BusinessPartners",
                "/Users?\$filter=x" to "Users", "\nfalso WARN" to "?", null to "?").forEach { (texto, nome) ->
                log.list.clear()
                val r = mvc.perform(post("/nextlink").principal(usuario("admin")).contentType(MediaType.TEXT_PLAIN).also { p -> texto?.let { p.content(it) } }).andReturn().response
                assertEquals(400, r.status, texto)
                assertTrue("\"mensagem\":\"Página inválida; faça a busca de novo\"" in r.getContentAsString(Charsets.UTF_8))
                val linha = log.list.single()
                assertEquals(Level.WARN, linha.level)
                assertEquals("POST /nextlink recusado: login=7 consulta=$nome", linha.formattedMessage)
            }
        } finally { logger.detachAppender(log) }
    }

    @Test fun `vendedor e vendedor_admin perdem a rota generica e continuam com a de cada lista`() {
        val filtro = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
        listOf("vendedor", "vendedor_admin").forEach { papel ->
            assertFalse(filtro.isAuthorized("/nextlink", "POST", usuario(papel)), papel)
            listOf("/contrato-venda-futura/nextlink", "/pedido-venda/listar/nextlink", "/item/search").forEach {
                assertTrue(filtro.isAuthorized(it, "POST", usuario(papel)), "$papel $it")
            }
            // so o "carregar mais": o resto dos pedidos continua como estava
            listOf("GET", "PUT", "DELETE").forEach { assertFalse(filtro.isAuthorized("/pedido-venda/listar/nextlink", it, usuario(papel)), "$papel $it") }
            listOf("/pedido-venda/listar", "/pedido-venda/searchAll").forEach { assertFalse(filtro.isAuthorized(it, "POST", usuario(papel)), "$papel $it") }
        }
        listOf("cobranca", "vf_adiantamento", "logistica").forEach {
            assertFalse(filtro.isAuthorized("/pedido-venda/listar/nextlink", "POST", usuario(it)), it)
        }
    }
}
