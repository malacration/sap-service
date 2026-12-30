package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.create.udo.VinculoAdiantamentoLogConfiguration
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.entity.UserDefinedObject
import br.andrew.sap.model.enums.YesNo
import br.andrew.sap.model.self.vendafutura.VinculoAdiantamentoLog
import br.andrew.sap.services.structs.UserFieldsMDService
import br.andrew.sap.services.structs.UserObjectsMDService
import br.andrew.sap.services.structs.UserTablesMDService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.math.BigDecimal

class VinculoAdiantamentoLogTest {
    @Test
    fun `udo de auditoria e criado sem permitir exclusao`() {
        val tables = mock<UserTablesMDService>()
        val fields = mock<UserFieldsMDService>()
        val objects = mock<UserObjectsMDService>()
        VinculoAdiantamentoLogConfiguration(tables, fields, objects)
        verify(fields, times(13)).findOrCreate(any())
        val udo = argumentCaptor<UserDefinedObject>()
        verify(objects).findOrCreate(udo.capture())
        assertEquals("AR_CF_ADT_VINCULO", udo.firstValue.Code)
        assertEquals(YesNo.tNO, udo.firstValue.CanDelete)
    }

    @Test
    fun `log preserva referencia e valores no payload do changeset`() {
        val log = VinculoAdiantamentoLog("codigo", 10, "VINCULO", 20, 30, BigDecimal("100.00"),
            "[40]", BigDecimal("100.00"), BigDecimal.ZERO, "Nome", "1", "2026-12-16", "17:00")
        val json = JacksonMappers.kotlin().writeValueAsString(log)
        assertTrue(json.contains("\"U_Contrato\":10"))
        assertTrue(json.contains("\"U_NovoEntry\":20"))
        assertTrue(json.contains("\"U_Antigos\":\"[40]\""))
    }
}
