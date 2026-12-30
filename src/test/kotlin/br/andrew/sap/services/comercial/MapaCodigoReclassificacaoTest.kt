package br.andrew.sap.services.comercial

import br.andrew.sap.model.comercial.MapaNode
import br.andrew.sap.model.comercial.MapaTipoDocumento
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class MapaCodigoReclassificacaoTest {
    private fun no(id: Int, codigo: String) = MapaNode(id = "L$id", tipo = MapaTipoDocumento.LANCAMENTO_CONTABIL, docEntry = id,
        docNum = "$id", cardCode = null, label = "", valor = null, data = null, status = null, situacao = codigo)

    @Test
    fun `mapa mostra baixada a reclassificacao apropriada de mes bloqueado, com uma consulta so`() {
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).doReturn(QueryResponse(rows = listOf(mapOf("TransId" to 1, "Codigo" to "VFEC", "Aberta" to "N"))))
        val mapa = mock<MapaRelacoesService>(defaultAnswer = org.mockito.Mockito.CALLS_REAL_METHODS)
        mapa.odbc = odbc
        assertEquals(listOf("VFEC", "VFET", "AROU"), mapa.comCodigoQueVale(listOf(no(1, "VFET"), no(2, "VFET"), no(1, "AROU"))).map { it.situacao })
        verify(odbc, times(1)).consultar(any(), any(), any())
    }
}
