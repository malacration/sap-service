package br.andrew.sap.services.comercial

import br.andrew.sap.services.structs.UserFieldsMDService
import br.andrew.sap.services.structs.UserObjectsMDService
import br.andrew.sap.services.structs.UserTablesMDService
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class DiagnosticoObjetosVendaFuturaTest {
    @Test
    fun `falhas isoladas nao impedem verificacao dos demais objetos`() {
        val fields = mock<UserFieldsMDService>()
        val tables = mock<UserTablesMDService>()
        val objects = mock<UserObjectsMDService>()
        whenever(fields.get(any(), any(), any())).thenThrow(IllegalStateException("offline"))
        whenever(tables.get(any(), any(), any())).thenThrow(IllegalStateException("offline"))
        whenever(objects.get(any(), any(), any())).thenThrow(IllegalStateException("offline"))
        assertDoesNotThrow { DiagnosticoObjetosVendaFutura(fields, tables, objects).verificar() }
        verify(fields, times(DiagnosticoObjetosVendaFutura.CAMPOS.size)).get(any(), any(), any())
        verify(tables, times(3)).get(any(), any(), any())
        verify(objects, times(3)).get(any(), any(), any())
    }

    @Test
    fun `catalogo inclui rastreio e metadados financeiros`() {
        val campos = DiagnosticoObjetosVendaFutura.CAMPOS
        assertEquals(16, campos.count { it.second.startsWith("portal_") })
        assertTrue(campos.containsAll(listOf("OINV" to "operacao_portal", "OINV" to "lib_desconto",
            "OINV" to "vencimento_original", "@AR_CF_LINHA" to "idTabela",
            "@AR_CONTRATO_FUTURO" to "tipoFrete", "@TRAVA_REGRA" to "Papel")))
    }
}
