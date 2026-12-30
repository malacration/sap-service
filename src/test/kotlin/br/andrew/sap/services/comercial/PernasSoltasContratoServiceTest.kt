package br.andrew.sap.services.comercial

import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal

/** O que a lista chama de "problema" e, principalmente, o que nao e. */
class PernasSoltasContratoServiceTest {
    private fun nota(total: String = "100", devolvido: String = "0", devolucoes: Int = if (devolvido == "0") 0 else 1, apropriado: String = "0",
                     apropriacoes: Int = if (apropriado == "0") 0 else 1, reclassificacoes: Int = 1, estornos: Int = devolucoes, debito: String = "0", credito: String = "0") =
        NotaIntegridade(1, "10", total.toBigDecimal(), devolvido.toBigDecimal(), devolucoes, apropriado.toBigDecimal(), apropriacoes, reclassificacoes,
            estornos, debito.toBigDecimal(), credito.toBigDecimal())

    private fun avaliar(nota: NotaIntegridade? = null, livre: String? = null, vararg soltas: PernaSolta) = PernasSoltasContratoService.avaliar(
        listOfNotNull(nota), soltas.toList() + listOfNotNull(livre?.let { PernaSolta("LIVRE", "0", it.toBigDecimal()) }), BigDecimal("1.00"))

    private val nada = listOf<String>()

    @Test fun `o andamento normal do contrato nao e problema`() {
        assertEquals(nada, avaliar())
        assertEquals(nada, avaliar(nota(debito = "100")), "esperando o cliente pagar")
        assertEquals(nada, avaliar(nota(debito = "100"), livre = "98.99"), "o que foi pago ainda nao cobre a nota")
        assertEquals(nada, avaliar(nota(apropriado = "100"), livre = "5000"), "sobra de adiantamento sem uso")
        assertEquals(nada, avaliar(nota(devolvido = "30", apropriado = "70")), "devolvida em parte e acertada")
        assertEquals(nada, avaliar(nota(devolvido = "100.05")), "centavos da devolucao")
        assertEquals(nada, avaliar(nota(total = "0", reclassificacoes = 0)), "saque direto")
        assertEquals(nada, avaliar(nota(devolvido = "30", apropriado = "70", estornos = 0)), "Estornos so conta a conta redutora: quem diz que falta e o SQL")
        assertEquals(nada, avaliar(nota()), "fechada a mao no SAP")
    }

    @Test fun `cada problema diz qual e, com o numero da nota`() {
        assertEquals(listOf("NF 10 entregue e ainda não conciliada com o adiantamento já pago"), avaliar(nota(debito = "100"), livre = "99"))
        assertEquals(listOf("NF 10 devolvida, com o adiantamento ainda usado por ela"), avaliar(nota(devolvido = "30", apropriado = "100")))
        assertEquals(listOf("NF 10 devolvida, com lançamentos ainda em aberto"), avaliar(nota(devolvido = "100", debito = "100", credito = "100"), livre = "500"))
        assertEquals(listOf("NF 10 já paga com adiantamento, com lançamentos ainda em aberto"), avaliar(nota(apropriado = "100", debito = "100"), livre = "500"))
        assertEquals(listOf("NF 10 usou adiantamento 2 vezes"), avaliar(nota(apropriado = "200", apropriacoes = 2)))
        assertEquals(listOf("NF 10 com 2 lançamentos de entrega; devia ter um"), avaliar(nota(apropriado = "100", reclassificacoes = 2)))
        assertEquals(listOf("NF 10 devolvida acima do valor dela"), avaliar(nota(devolvido = "101")))
    }

    @Test fun `notas canceladas e adiantamentos devolvidos`() {
        fun solta(tipo: String) = avaliar(null, null, PernaSolta(tipo, "55"))
        assertEquals(listOf("NF 55 cancelada, com o lançamento da entrega ainda em aberto"), solta("CANCELADA_RECLASSIFICADA"))
        assertEquals(listOf("NF 55 cancelada, com o adiantamento ainda usado por ela"), solta("CANCELADA_APROPRIADA"))
        assertEquals(listOf("Adiantamento 55 devolvido, mas ainda ligado ao contrato"), solta("ADIANTAMENTO_DEVOLVIDO"))
        assertEquals(listOf("NF 55 devolvida sem o estorno da entrega"), solta("DEVOLVIDA_SEM_ESTORNO"))
        assertEquals(listOf("NF 55 devolvida, com lançamentos ainda em aberto"), solta("DEVOLVIDA_SEM_BASE"))
        assertThrows<IllegalStateException> { solta("NOVO") }
    }

    @Test fun `cada contrato fica com os problemas dele, e o limpo nao aparece`() {
        val linhaNota = mapOf("Nota" to 1, "DocNum" to "10", "Total" to "100", "Devolvido" to "0", "Devolucoes" to 0, "Apropriado" to "0", "Apropriacoes" to 0,
            "Reclassificacoes" to 1, "Estornos" to 0, "Debito" to "100", "Credito" to "0")
        val odbc = mock<OdbcClient> {
            on { consultarAte(eq(2), any(), eq(mapOf("contratos" to listOf(3, 2, 1))), any()) }.thenReturn(QueryResponse(rows = listOf(
                mapOf("Contrato" to 1, "Tipo" to "ADIANTAMENTO_DEVOLVIDO", "Documento" to 55, "Valor" to 0),
                mapOf("Contrato" to 2, "Tipo" to "LIVRE", "Documento" to 0, "Valor" to "100"))))
            on { consultarAte(eq(2), any(), eq(mapOf("contrato" to listOf(3, 2, 1), "conta" to "1")), any()) }.thenReturn(QueryResponse(rows =
                listOf(linhaNota + ("Contrato" to 2), linhaNota + ("Contrato" to 3))))
        }
        val service = PernasSoltasContratoService(odbc, IntegridadeContratoVendaFutura(odbc, mock(), "1", BigDecimal.ONE), BigDecimal.ONE)
        assertEquals(mapOf(1 to listOf("Adiantamento 55 devolvido, mas ainda ligado ao contrato"),
            2 to listOf("NF 10 entregue e ainda não conciliada com o adiantamento já pago")), service.problemas(listOf(3, 2, 1), 2))
        assertEquals(emptyMap<Int, List<String>>(), service.problemas(emptyList(), 2))
    }
}
