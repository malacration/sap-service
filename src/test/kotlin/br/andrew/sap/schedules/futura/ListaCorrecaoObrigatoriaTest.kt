package br.andrew.sap.schedules.futura

import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.correcao.CatalogoCorrecoes
import br.andrew.sap.services.comercial.correcao.ContratosEmCorrecao
import br.andrew.sap.services.comercial.correcao.CorrecaoPendenciaConsulta
import br.andrew.sap.services.comercial.correcao.CorrecaoPendenciaService
import br.andrew.sap.services.comercial.correcao.DecisaoContratoService
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.documents.CreditNotesService
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.security.AuthService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.FilterType
import kotlin.reflect.KClass

/** As rotinas da venda futura sobem com a lista real da "Correcao de pendencias" e a trava do contrato, e nao sobem sem elas. */
class ListaCorrecaoObrigatoriaTest {
    @Configuration
    @ComponentScan(basePackageClasses = [CatalogoCorrecoes::class], excludeFilters = [ComponentScan.Filter(
        type = FilterType.ASSIGNABLE_TYPE, classes = [CorrecaoPendenciaService::class, CorrecaoPendenciaConsulta::class, DecisaoContratoService::class])])
    class Lista

    private val dependencias = listOf(AuthService::class, BankPlusService::class, BatchService::class, JournalEntriesService::class,
        CreditNotesService::class, InternalReconciliationsService::class, InvoiceService::class, DownPaymentService::class,
        EstornoReclassificacaoVendaFuturaService::class, OdbcClient::class, SobraAdiantamentoVendaFuturaService::class,
        CorrecaoPendenciaService::class, DecisaoContratoService::class, TravaContratoVendaFutura::class, ConciliacaoDevolucaoEntregaService::class)

    private fun runner(schedule: Class<*>, sem: KClass<*>? = null) = ApplicationContextRunner()
        .withInitializer { c -> dependencias.filter { it != sem }.forEach { c.beanFactory.registerSingleton(it.qualifiedName!!, Mockito.mock(it.java)) } }
        .withPropertyValues("sap.service.layer.companyDB=SBOGRUPOROVEMA", "venda-futura.adiantamento-item=FIN0000002",
            "venda-futura.conta-controle=2.1.2.001.00004")
        .withUserConfiguration(schedule)

    @Test
    fun `as duas rotinas recebem o catalogo da empresa conectada`() {
        runner(ConciliacaoVendaFuturaSchedule::class.java).withUserConfiguration(ReclassificacaoEntregaVendaFuturaSchedule::class.java,
            Lista::class.java).run { contexto ->
            assertEquals(null, contexto.startupFailure)
            val catalogo = contexto.getBean(ContratosEmCorrecao::class.java)
            assertSame(catalogo, contexto.getBean(ConciliacaoVendaFuturaSchedule::class.java).listaCorrecao)
            assertSame(catalogo, contexto.getBean(ReclassificacaoEntregaVendaFuturaSchedule::class.java).listaCorrecao)
            assertTrue(catalogo.contemContrato(177))
        }
    }

    @Test
    fun `sem a lista a aplicacao nao sobe`() {
        listOf(ConciliacaoVendaFuturaSchedule::class.java, ReclassificacaoEntregaVendaFuturaSchedule::class.java).forEach { schedule ->
            runner(schedule).run { contexto ->
                val falha = requireNotNull(contexto.startupFailure) { "subiu sem a lista" }
                assertTrue("ListaCorrecaoPendencias" in falha.message.orEmpty(), falha.message)
            }
        }
    }

    @Test
    fun `sem a trava do contrato a aplicacao nao sobe`() {
        listOf(ConciliacaoVendaFuturaSchedule::class.java, ReclassificacaoEntregaVendaFuturaSchedule::class.java).forEach { schedule ->
            runner(schedule, sem = TravaContratoVendaFutura::class).withUserConfiguration(Lista::class.java).run { contexto ->
                val falha = requireNotNull(contexto.startupFailure) { "subiu sem a trava" }
                assertTrue("TravaContratoVendaFutura" in falha.message.orEmpty(), falha.message)
            }
        }
    }
}
