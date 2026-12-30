package br.andrew.sap.services.fiscal

import br.andrew.sap.infrastructure.configurations.fiscal.BankPlusEnvrioment
import br.andrew.sap.model.bankplus.Empresa
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpStatus
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.mock.http.client.MockClientHttpResponse
import org.springframework.web.client.RestTemplate

/** The slip is created by this exact address: same bytes as when it was built from the company the bank answered. */
class BankPlusEnderecoBoletoTest {
    private val anteriores = BankPlusService.empresas
    private val pedidos = mutableListOf<String>()
    private val rest = RestTemplate().also { r -> r.interceptors.add(ClientHttpRequestInterceptor { req, _, _ ->
        pedidos += "${req.method} ${req.uri}"
        MockClientHttpResponse("pdf".toByteArray(), HttpStatus.OK)
    }) }
    private val service = BankPlusService(BankPlusEnvrioment().also {
        it.host = "https://bank.example.invalid"; it.base = "base"; it.token = "token-de-teste"
    }, rest)

    init { BankPlusService.empresas = listOf(Empresa().also { it.id = "77"; it.codigoDaFilial = "2" }) }

    @AfterEach fun restaurar() { BankPlusService.empresas = anteriores }

    @Test
    fun `address of the slip for each kind of document`() {
        OrigemBoletoEnum.entries.forEach { service.geraBoletos(2, 16797, 0, it) }
        service.geraBoletos(2, 1234567, 12, OrigemBoletoEnum.notafiscal, comPrazo = true)
        val inicio = "POST https://bank.example.invalid/api/v2/base/cobranca/2"
        assertEquals(listOf("$inicio/notafiscal/16797/boletos?parcela=0&impresso=S", "$inicio/adiantamento/16797/boletos?parcela=0&impresso=S",
            "$inicio/lcm/16797/boletos?parcela=0&impresso=S", "$inicio/notafiscal/1234567/boletos?parcela=12&impresso=S"), pedidos)
    }

    @Test
    fun `branch unknown to the bank is still refused`() {
        assertEquals("Filial nao encontrada", assertThrows<Exception> { service.geraBoletos(3, 1, 1, OrigemBoletoEnum.lcm) }.message)
        assertEquals(emptyList<String>(), pedidos)
    }
}
