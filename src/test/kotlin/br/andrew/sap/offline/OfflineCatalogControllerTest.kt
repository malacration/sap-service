package br.andrew.sap.offline

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class OfflineCatalogControllerTest {
    private val store = mock<OfflineCatalogStore>()
    private val mvc = MockMvcBuilders.standaloneSetup(OfflineCatalogController(store)).setMessageConverters(JacksonMappers.springHttpConverter()).build()
    private val usuario = User("606", "Fulano", UserOriginEnum.EmployeesInfo, "fulano", bussinesPlace = listOf(2), roles = listOf("vendedor"))

    @Test
    fun `sem conseguir consultar o vendedor o catalogo nao e gerado`() {
        usuario.vinculoVendedorFalhou = true
        mvc.perform(post("/offline/catalog/jobs").principal(usuario)).andExpect(status().isServiceUnavailable)
            .andExpect(jsonPath("$.mensagem", containsString("catálogo offline não foi gerado")))
        verifyNoInteractions(store)
    }

    @Test
    fun `com o vendedor consultado o pedido segue`() {
        whenever(store.request(any(), any())).thenReturn(OfflineCatalogJob("j1", "k", OfflineUserContext.from(usuario)))
        mvc.perform(post("/offline/catalog/jobs").principal(usuario)).andExpect(status().isAccepted).andExpect(jsonPath("$.id").value("j1"))
    }
}
