package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.rastreio.EventoContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal

class PlanosEqualizacaoServiceTest {
    private val eventos = mock<EventoContratoService>()
    private val batch = mock<BatchService>()
    private val service = PlanosEqualizacaoService(eventos, batch, mock())
    private val novos = (1..30).map { NovoTituloEqualizacao("2099-01-%02d".format(it), BigDecimal("1234.5$it".take(7))) }

    private fun gravadas(): Pair<PlanoEqualizacaoGravado, List<EventoContrato>> {
        val plano = service.gravar(1, BigDecimal("37035.00"), BigDecimal("0.00"), listOf(3, 4), novos)
        val lote = argumentCaptor<BatchList>()
        verify(batch).run(lote.capture())
        return plano to lote.firstValue.toList().map {
            @Suppress("UNCHECKED_CAST") val m = it.payload as Map<String, Any?>
            EventoContrato(Code = m["Code"].toString(), U_Contrato = 1, U_Tipo = m["U_Tipo"].toString(), U_Data = m["U_Data"].toString(),
                U_Hora = m["U_Hora"].toString(), U_Detalhe = m["U_Detalhe"].toString())
        }
    }

    @Test
    fun `plano grande cabe em partes de um changeset e volta igual, em qualquer ordem`() {
        val (plano, linhas) = gravadas()
        assertTrue(linhas.size > 1)
        assertTrue(linhas.all { it.U_Detalhe!!.length <= 254 && it.Code.length <= 50 })
        whenever(eventos.getAll(eq(EventoContrato::class.java), any<Filter>())).thenReturn(linhas.reversed())
        assertEquals(plano, service.ultimo(1))
    }

    @Test
    fun `plano com parte faltando nao e usado`() {
        val (_, linhas) = gravadas()
        whenever(eventos.getAll(eq(EventoContrato::class.java), any<Filter>())).thenReturn(linhas.drop(1))
        assertThrows<IllegalStateException> { service.ultimo(1) }
    }

    /** O filtro da primeira emissao ja procurou "equalizar-", o id do job, e nao via nenhuma equalizacao. */
    @Test
    fun `a consulta da primeira emissao reconhece a marca que o plano grava`() {
        val sql = br.andrew.sap.services.odbc.SqlResource.carregar("odbc/contrato-primeira-emissao.sql")
        val comeco = Regex("""NOT LIKE '([^'%]+)%'""").find(sql)!!.groupValues[1]
        assertTrue(gravadas().first.operacao.startsWith(comeco), comeco)
    }
}
