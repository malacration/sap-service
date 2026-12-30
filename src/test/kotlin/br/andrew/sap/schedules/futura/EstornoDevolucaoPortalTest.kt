package br.andrew.sap.schedules.futura

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.Product
import br.andrew.sap.services.comercial.EstornoReclassificacaoVendaFuturaService
import br.andrew.sap.services.comercial.ListaCorrecaoPendencias
import br.andrew.sap.services.comercial.travaLocal
import br.andrew.sap.services.documents.CreditNotesService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

/**
 * A TN 88 (SBO_SP_VALIDACAO_VENDA_FUTURA) recusa ORIN incluida com U_conciliar_automatico = 0, entao a
 * devolucao do portal entra com 1 (conferido em HMG 2026-12-18). O VFDV e as conciliacoes sao da propria
 * operacao do portal: o estorno() nao pode lancar outro VFDV nem zerar a marca no meio dela.
 */
class EstornoDevolucaoPortalTest {

    private val creditNotes = mock<CreditNotesService>()
    private val estorno = mock<EstornoReclassificacaoVendaFuturaService>()
    private val lista = mock<ListaCorrecaoPendencias>()
    private val schedule = ReclassificacaoEntregaVendaFuturaSchedule(
        mock(), mock(), mock(), mock(), creditNotes, mock(), mock(), mock(), estorno, mock(), lista,
        listOf(11), "FIN0000002", 79, "2.1.2.001.00004"
    ).also { it.trava = travaLocal() }

    private fun devolucao(operacao: String?) = Invoice("C1", null, listOf(Product("PAC0000099", "3", "0").also {
        it.BaseType = 13; it.BaseEntry = 273730; it.BaseLine = 0
    }), "11").also { it.docEntry = 326673; it.docNum = "3177"; it.U_venda_futura = 627; it.U_operacao_portal = operacao }

    private fun noSap(vararg paginas: List<Invoice>) {
        val odatas = paginas.mapIndexed { i, pagina ->
            OData(linkedMapOf<String, Any?>("value" to OData().mapper.writeValueAsString(pagina)).also {
                if (i < paginas.size - 1) it["odata.nextLink"] = "CreditNotes?\$skip=${(i + 1) * 20}"
            })
        }
        org.mockito.kotlin.whenever(creditNotes.get(any<Filter>())).doReturn(odatas.first())
        org.mockito.kotlin.whenever(creditNotes.getAllNextBy(any(), eq(Invoice::class.java)))
            .doAnswer { odatas.flatMap { it.tryGetValues(Invoice::class.java) } }
    }

    private fun noSap(d: Invoice) = noSap(listOf(d))

    @Test
    fun `devolucao do portal fica com a operacao`() {
        noSap(devolucao("devolucao-entrega:273730:chave-0002"))
        schedule.estorno()
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test
    fun `devolucao feita no SAP segue no estorno`() {
        noSap(devolucao(null))
        schedule.estorno()
        verify(creditNotes).update(eq("{ \"U_conciliar_automatico\" : \"0\"}"), eq("326673"))
    }

    @Test
    fun `devolucao da lista de correcao fica com a correcao`() {
        noSap(devolucao(null))
        org.mockito.kotlin.whenever(lista.contemDevolucao(326673)).doReturn(true)
        nadaEstornado()
    }

    @Test
    fun `contrato da lista de correcao e pulado inteiro, mesmo com devolucao fora dela`() {
        noSap(devolucao(null))
        org.mockito.kotlin.whenever(lista.contemContrato(627)).doReturn(true)
        nadaEstornado()
    }

    /** Lista real de producao: a devolucao nao existia no levantamento, a nota sim (C6-68004, contrato 392). */
    @Test
    fun `devolucao nova de nota da lista nao e estornada, nem com outro contrato`() {
        val catalogo = br.andrew.sap.services.comercial.correcao.CatalogoCorrecoes("SBOGRUPOROVEMA")
        val correcao = mock<br.andrew.sap.services.comercial.correcao.CorrecaoPendenciaService>()
        val lista = br.andrew.sap.services.comercial.correcao.ContratosEmCorrecao(catalogo, correcao, mock())
        val real = ReclassificacaoEntregaVendaFuturaSchedule(mock(), mock(), mock(), mock(), creditNotes, mock(), mock(), mock(), estorno,
            mock(), lista, listOf(11), "FIN0000002", 79, "2.1.2.001.00004").also { it.trava = travaLocal() }
        listOf(392 to 152168, 392 to 999998, 999997 to 152168).forEach { (contrato, nota) ->
            val nova = devolucao(null).also { it.docEntry = 999999; it.U_venda_futura = contrato; it.DocumentLines.single().BaseEntry = nota }
            org.junit.jupiter.api.Assertions.assertFalse(catalogo.contemDevolucao(999999))
            noSap(nova)
            real.estorno()
        }
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
        noSap(devolucao(null).also { it.docEntry = 999999; it.U_venda_futura = 999997; it.DocumentLines.single().BaseEntry = 999998 })
        real.estorno()
        verify(creditNotes).update(any<String>(), eq("999999"))

        // terminadas as correcoes do contrato, a devolucao nova volta a ser da rotina
        org.mockito.kotlin.whenever(correcao.andamento(any())).doAnswer { c ->
            c.getArgument<List<br.andrew.sap.services.comercial.correcao.CorrecaoPendencia>>(0)
                .associate { it.id to br.andrew.sap.services.comercial.correcao.AndamentoCorrecao.CONCLUIDA } }
        lista.agora = { java.time.Instant.now().plusSeconds(3600) }
        noSap(devolucao(null).also { it.docEntry = 999998; it.U_venda_futura = 392; it.DocumentLines.single().BaseEntry = 152168 })
        real.estorno()
        verify(creditNotes).update(any<String>(), eq("999998"))
    }

    @Test
    fun `falha ao ler a lista nao estorna nada`() {
        noSap(devolucao(null))
        org.mockito.kotlin.whenever(lista.contemContrato(any())).thenThrow(IllegalStateException("lista ilegivel"))
        nadaEstornado()
    }

    private fun nadaEstornado() {
        schedule.estorno()
        verify(estorno, never()).estornar(any(), any(), any())
        verify(creditNotes, never()).update(any<String>(), any<String>())
    }

    @Test
    fun `uma pagina cheia de devolucoes do portal nao segura a devolucao manual seguinte`() {
        val portal = (1..20).map { i -> devolucao("devolucao-entrega:273730:chave-$i").also { it.docEntry = 1000 + i } }
        noSap(portal, listOf(devolucao(null)))
        schedule.estorno()
        verify(creditNotes).getAllNextBy(any(), eq(Invoice::class.java))
        verify(creditNotes).update(eq("{ \"U_conciliar_automatico\" : \"0\"}"), eq("326673"))
        verify(creditNotes, org.mockito.kotlin.times(1)).update(any<String>(), any<String>())
    }
}
