package br.andrew.sap.services.document

import br.andrew.sap.services.comercial.ConferenciaPixAdiantamento
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.function.Supplier

/** A utilizacao errada so aparece na devolucao (o SAP recusa por falta de CFOP): sem configurar, a aplicacao nao sobe. */
class UtilizacaoAdiantamentoObrigatoriaTest {
    private val chave = "venda-futura.adiantamento-utilizacao"

    @Suppress("UNCHECKED_CAST")
    private fun runner(): ApplicationContextRunner {
        val construtor = DownPaymentService::class.java.constructors.single { c -> c.parameters.any { it.isAnnotationPresent(Value::class.java) } }
        return construtor.parameters.filter { !it.isAnnotationPresent(Value::class.java) }.map { it.type as Class<Any> }.distinct()
            .fold(ApplicationContextRunner()) { r, tipo -> r.withBean(tipo, Supplier { mock(tipo) }) }
            // fora do construtor
            .withBean(OdbcClient::class.java, Supplier { mock(OdbcClient::class.java) })
            .withBean(HistoricoContratoService::class.java, Supplier { mock(HistoricoContratoService::class.java) })
            .withBean(ConferenciaPixAdiantamento::class.java, Supplier { mock(ConferenciaPixAdiantamento::class.java) })
            .withBean(br.andrew.sap.services.uzzipay.PixCamposSap::class.java, Supplier { mock(br.andrew.sap.services.uzzipay.PixCamposSap::class.java) })
            .withBean(DownPaymentService::class.java)
    }

    @Test fun `sem a utilizacao ou com ela vazia a aplicacao nao sobe`() {
        runner().run { ctx ->
            val causas = generateSequence(ctx.startupFailure) { it.cause }.mapNotNull { it.message }.toList()
            assertTrue(causas.any { chave in it }, causas.toString())
        }
        runner().withPropertyValues("$chave=").run { ctx -> assertTrue(ctx.startupFailure != null) }
    }

    @Test fun `com a utilizacao sobe e usa a configurada`() {
        runner().withPropertyValues("$chave=79").run { ctx ->
            assertEquals(null, ctx.startupFailure)
            assertEquals(79, ctx.getBean(DownPaymentService::class.java).vfUtilizacao)
        }
    }

    @Test fun `registro automatico de boleto exige configuracao explicita`() {
        val contexto = runner().withPropertyValues("$chave=79")
        contexto.run { ctx -> assertEquals(false, ctx.getBean(DownPaymentService::class.java).boletoAutomatico) }
        contexto.withPropertyValues("venda-futura.boleto-automatico=true")
            .run { ctx -> assertEquals(true, ctx.getBean(DownPaymentService::class.java).boletoAutomatico) }
    }
}
