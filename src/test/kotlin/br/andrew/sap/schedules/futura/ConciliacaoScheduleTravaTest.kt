package br.andrew.sap.schedules.futura

import JournalEntry
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.journal.JournalEntriesService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate

/**
 * A devolucao do portal desfaz a apropriacao e reapropria o saldo sob a trava do contrato. O schedule
 * de apropriacao usa a mesma trava (contrato ocupado fica para a proxima rodada) e reconfere a nota e o
 * VFET dentro dela, porque os leu antes.
 */
class ConciliacaoScheduleTravaTest {

    private val journals = mock<JournalEntriesService>()
    private val invoices = mock<InvoiceService>()
    private val sobra = mock<SobraAdiantamentoVendaFuturaService>()
    private val trava = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>())
    private val schedule = ConciliacaoVendaFuturaSchedule(journals, invoices, sobra, listOf(11)).also { it.trava = trava }

    private fun nota(estornada: Int) = Invoice("C1", null, listOf(), "11").also {
        it.docEntry = 273730; it.docNum = "75656"; it.U_venda_futura = 627; it.U_vf_estornada = estornada
    }

    private val vfet = JournalEntry(listOf(), "Reclassificação entrega").also { it.JdtNum = 1533472; it.TransactionCode = "VFET" }

    private fun noSap(estornada: Int, codigo: String) {
        val mapper = OData().mapper
        whenever(invoices.getById(273730)).doReturn(OData(linkedMapOf("value" to mapper.writeValueAsString(nota(estornada)))))
        val lancamento = JournalEntry(listOf(), "Reclassificação entrega").also { it.JdtNum = 1533472; it.TransactionCode = codigo }
        whenever(journals.getById(1533472)).doReturn(OData(linkedMapOf("value" to mapper.writeValueAsString(lancamento))))
    }

    @Test
    fun `contrato ocupado fica para a proxima rodada`() {
        noSap(0, "VFET")
        trava.executar(627) { schedule.apropriarNaTrava(nota(0), vfet) }
        verify(sobra, never()).apropriar(any(), any())
    }

    @Test
    fun `devolucao terminada enquanto aguardava nao e apropriada`() {
        noSap(1, "VFET")
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra, never()).apropriar(any(), any())
    }

    @Test
    fun `reclassificacao que virou VFEC nao e apropriada de novo`() {
        noSap(0, "VFEC")
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra, never()).apropriar(any(), any())
    }

    @Test
    fun `contrato livre apropria com a nota relida`() {
        noSap(0, "VFET")
        schedule.apropriarNaTrava(nota(0), vfet)
        verify(sobra).apropriar(argThat { docEntry == 273730 && U_vf_estornada == 0 }, any())
    }
}
