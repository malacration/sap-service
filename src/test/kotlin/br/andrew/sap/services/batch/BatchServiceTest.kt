package br.andrew.sap.services.batch

import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.abstracts.EntitiesService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.web.client.RestTemplate

class BatchServiceTest {

    private data class BatchPayload(private val id: String) : BatchId {
        override fun getId(): String = id
    }

    @Test
    fun `should generate close operation without request body`() {
        val restTemplate = mock<RestTemplate>()
        val env = mock<SapEnvrioment>()
        val bpService = mock<BusinessPartnersService>()
        val authService = mock<AuthService>()
        val service = BatchService(restTemplate, env, bpService, authService)
        val orderService = mock<EntitiesService<*>>()
        val payload = BatchPayload("130939")

        whenever(orderService.path()).thenReturn("/b1s/v1/Orders")

        val body = service.body("batch-test", BatchList().add(BatchMethod.CLOSE, payload, orderService))
            .toString(Charsets.UTF_8)

        assertTrue(body.contains("--batch_batch-test"))
        assertTrue(body.contains("changeset_"))
        assertTrue(body.contains("POST /b1s/v1/Orders(130939)/Close"))
        assertFalse(body.contains("{}"))
    }

    @Test
    fun `manda header por requisicao dentro do changeset`() {
        // O PATCH que substitui colecao filha precisa do B1S-ReplaceCollectionsOnPatch: sem ele o
        // Service Layer faz merge e devolve 200 sem apagar a linha omitida. Antes nao havia lugar
        // pra esse header no batch, so o Content-Type fixo.
        val service = batchService()
        val entityService = mock<EntitiesService<*>>()
        whenever(entityService.path()).thenReturn("/b1s/v1/COB_TITULO")

        val body = service.body(
            "batch-test",
            BatchList().add(
                BatchMethod.PATCH, BatchPayload("'NF-500-1'"), entityService,
                mapOf("B1S-ReplaceCollectionsOnPatch" to "true"),
            ),
        ).toString(Charsets.UTF_8)

        assertTrue(body.contains("PATCH /b1s/v1/COB_TITULO('NF-500-1')"), body)
        assertTrue(body.contains("B1S-ReplaceCollectionsOnPatch: true"), body)
        assertTrue(body.contains("Content-Type: application/json"), "PATCH continua com corpo")
    }

    @Test
    fun `sem header informado nada muda pra quem ja usava batch`() {
        val service = batchService()
        val entityService = mock<EntitiesService<*>>()
        whenever(entityService.path()).thenReturn("/b1s/v1/Orders")

        val body = service.body("batch-test", BatchList().add(BatchMethod.PATCH, BatchPayload("130939"), entityService))
            .toString(Charsets.UTF_8)

        assertFalse(body.contains("B1S-"), body)
    }

    @Test
    fun `DELETE vai sem corpo, como as acoes Cancel e Close`() {
        // hasRequestBody era decidido pelo sufixo da URL, e DELETE termina em ")" igual ao PATCH -
        // sem olhar o metodo, ia um corpo JSON num DELETE.
        val service = batchService()
        val entityService = mock<EntitiesService<*>>()
        whenever(entityService.path()).thenReturn("/b1s/v1/COB_TITULO")

        val body = service.body("batch-test", BatchList().add(BatchMethod.DELETE, BatchPayload("'NF-500-1'"), entityService))
            .toString(Charsets.UTF_8)

        assertTrue(body.contains("DELETE /b1s/v1/COB_TITULO('NF-500-1')"), body)
        assertTrue(body.contains("Content-Length: 0"), body)
        assertFalse(body.contains("Content-Type: application/json"), "DELETE nao leva corpo")
    }

    @Test
    fun `acentos trocados voltam ao normal e texto certo nao muda`() {
        val certo = "Não é permitido: saldo disponível até zerar"
        assertEquals(certo, batchService().comAcentos(String(certo.toByteArray(), Charsets.ISO_8859_1)))
        listOf(certo, "sem acento", "R\u20ac 10 disponível", "").forEach { assertEquals(it, batchService().comAcentos(it)) }
    }

    private fun batchService() = BatchService(mock<RestTemplate>(), mock<SapEnvrioment>(), mock(), mock())

    @Test
    fun `should build close http verb for entities`() {
        val service = mock<EntitiesService<*>>()
        val payload = BatchPayload("130939")

        whenever(service.path()).thenReturn("/b1s/v1/Orders")

        val http = BatchMethod.CLOSE.getHttp(service, payload)

        assertTrue(http == "POST /b1s/v1/Orders(130939)/Close")
    }

    @Test
    fun `erro do batch diz qual item o SAP recusou`() {
        // Ordem de carregamento: "(17) ... titulo vencido" sem dizer o pedido obrigava a testar um a um.
        val service = BatchService(mock(), mock(), mock(), mock())
        val orders = mock<EntitiesService<*>>()
        val lista = BatchList()
            .add(BatchItem(BatchMethod.PATCH, BatchPayload("1"), orders, descricao = "Pedido 80123"))
            .add(BatchItem(BatchMethod.PATCH, BatchPayload("2"), orders, descricao = "Pedido 80124"))
        val erro = BatchResponse(400, null, false, "-1", "(17) Não é permitido realizar venda para cliente com titulo vencido", contentId = 2)

        assertEquals("Pedido 80124: 400 - (17) Não é permitido realizar venda para cliente com titulo vencido",
            service.mensagemDeErro(listOf(erro), listOf(lista)))
        // Sem descricao, Content-ID fora da lista ou mais de um changeset: mensagem de antes.
        assertEquals("400 - x", service.mensagemDeErro(listOf(erro.copy(errorMessage = "x", contentId = 9)), listOf(lista)))
        assertEquals("400 - x", service.mensagemDeErro(listOf(erro.copy(errorMessage = "x")), listOf(lista, lista)))
        assertEquals("400 - x", service.mensagemDeErro(listOf(erro.copy(errorMessage = "x", contentId = null)), listOf(lista)))
        // Resposta sem Content-ID num lote de um item: so pode ter sido ele.
        val umItem = BatchList().add(BatchItem(BatchMethod.PATCH, BatchPayload("1"), orders, descricao = "Pedido 80123"))
        assertEquals("Pedido 80123: 400 - x", service.mensagemDeErro(listOf(erro.copy(errorMessage = "x", contentId = null)), listOf(umItem)))
        // Content-ID presente e desconhecido nao cai no fallback.
        assertEquals("400 - x", service.mensagemDeErro(listOf(erro.copy(errorMessage = "x", contentId = 99)), listOf(umItem)))
    }

    @Test
    fun `so uma resposta recusada de um unico changeset confirma rollback do lote`() {
        val service = batchService()
        val lista = BatchList().add(BatchMethod.POST, BatchPayload("1"), mock<EntitiesService<*>>())
        val recusada = BatchResponse(400, null, false, "-1", "Recusado")
        val outra = BatchResponse(201, null, true)

        assertEquals(recusada, service.recusaDoLote(listOf(recusada), listOf(lista)).recusaAtomica)
        assertNull(service.recusaDoLote(listOf(recusada), listOf(lista, lista)).recusaAtomica)
        assertNull(service.recusaDoLote(listOf(outra, recusada), listOf(lista)).recusaAtomica)
    }
}
