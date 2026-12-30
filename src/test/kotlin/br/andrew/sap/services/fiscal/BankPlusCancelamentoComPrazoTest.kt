package br.andrew.sap.services.fiscal

import br.andrew.sap.infrastructure.configurations.fiscal.BankPlusEnvrioment
import br.andrew.sap.model.bankplus.Boleto
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestTemplate
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** O cancelamento e um PATCH, que o cliente de leitura com prazo nao sabe enviar. */
class BankPlusCancelamentoComPrazoTest {
    private val pedidos = mutableListOf<String>()
    private val liberar = CountDownLatch(1)
    private var demorar = false
    private val servidor = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
        it.createContext("/") { troca ->
            pedidos += "${troca.requestMethod} ${troca.requestURI.path}"
            if (demorar) liberar.await(10, TimeUnit.SECONDS)
            troca.sendResponseHeaders(200, -1)
            troca.close()
        }
        it.start()
    }
    private val service = BankPlusService(BankPlusEnvrioment().also {
        it.host = "http://127.0.0.1:${servidor.address.port}"; it.base = "base"; it.token = "token-de-teste"
    }, RestTemplate(), 1)

    @AfterEach
    fun parar() {
        liberar.countDown()
        servidor.stop(0)
    }

    @Test
    fun `cancela com PATCH`() {
        service.cancelarBoleto(Boleto().also { it.id = 5 }, comPrazo = true)
        assertEquals(listOf("PATCH /api/v2/base/cobranca/boletos/5/cancelar"), pedidos)
    }

    @Test
    fun `BankPlus sem resposta nao prende a rotina`() {
        demorar = true
        assertThrows<ResourceAccessException> { service.cancelarBoleto(Boleto().also { it.id = 5 }, comPrazo = true) }
    }
}
