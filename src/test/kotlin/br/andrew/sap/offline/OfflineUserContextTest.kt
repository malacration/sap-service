package br.andrew.sap.offline

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** O catalogo e gerado depois, com o usuario guardado: o recorte tem de ser o mesmo da tela. */
class OfflineUserContextTest {
    private val mapper = JacksonMappers.kotlin()
    private val usuario = User("901", "Ana", UserOriginEnum.EmployeesInfo, "ana", "", "", listOf(2), listOf("vendedor")).also { it.salesPersonCode = 60 }

    @Test fun `o vendedor vinculado continua no usuario guardado`() {
        val guardado = mapper.readValue(mapper.writeValueAsString(OfflineUserContext.from(usuario)), OfflineUserContext::class.java)
        assertEquals("60", guardado.toUser().vendedorDoRecorte())
    }

    @Test fun `usuario guardado antes do campo continua valendo`() {
        val antigo = """{"id":"60","name":"Ana","origin":"SalePerson","userName":"ana","emailAddress":null,"businessPlaces":[2],"roles":["vendedor"]}"""
        assertEquals("60", mapper.readValue(antigo, OfflineUserContext::class.java).toUser().vendedorDoRecorte())
    }
}
