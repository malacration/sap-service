package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.model.estoque.Item
import br.andrew.sap.services.stock.ItemsService
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.web.client.ResourceAccessException
import java.nio.file.Files
import java.nio.file.Path

/** A mascara das chaves do SAP mora no log: o que sai direto no console escapa dela. */
class EstoqueFalhaNoLogTest {
    @Test
    fun `falha ao excluir a contagem vai para o log com a causa`() {
        val falha = ResourceAccessException("I/O error on DELETE request for \"https://sap/b1s/v1/StockTakings(ItemCode='PAC1',WarehouseCode='100.01')\"")
        val item = mock<Item> { on { ItemWarehouseInfoCollection }.thenThrow(falha) }
        val itens = mock<ItemsService>()
        whenever(itens.getAll(any<Class<Item>>(), any<Filter>())).thenReturn(listOf(item))
        val log = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(EstoqueController::class.java) as Logger
        logger.addAppender(log)
        try { EstoqueController(itens, mock()).index() } finally { logger.detachAppender(log) }
        assertEquals(falha.message, log.list.single().throwableProxy.message)
    }

    @Test
    fun `nenhum codigo escreve direto no console`() {
        val direto = Regex("printStackTrace\\(|System\\.(out|err)\\b|(?<![.\\w])print(ln)?\\(")
        val achados = Files.walk(Path.of("src/main/kotlin")).use { arquivos ->
            arquivos.filter { it.toString().endsWith(".kt") }.toList().flatMap { arquivo ->
                Files.readAllLines(arquivo).filter(direto::containsMatchIn).map { "$arquivo: ${it.trim()}" }
            }
        }
        assertEquals(emptyList<String>(), achados)
    }
}
