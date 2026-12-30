package br.andrew.sap.controllers.cadastro

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.cadastro.Branch
import br.andrew.sap.services.cadastro.BussinessPlaceService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

class BranchControllerTest {
    private val service = mock<BussinessPlaceService> {
        on { getAll(eq(Branch::class.java), any()) } doReturn listOf(Branch(2, "Matriz"), Branch(4, "AC"), Branch(11, "RO"))
        on { getFilialByEmployee(606) } doReturn listOf(Branch(2, "Matriz"))
        on { getFilialBySalesPerson(77) } doReturn listOf(Branch(4, "AC"))
    }

    private fun filiais(id: String, origem: UserOriginEnum, role: String, vararg doLogin: Int) =
        BranchController(service, service).get(User(id, "Teste", origem, "teste", bussinesPlace = doLogin.toList(), roles = listOf(role)))
            .body!!.map { it.BPLId }

    @Test
    fun `login interno ve as filiais do cadastro e as que o token guardou`() {
        listOf("cobranca", "vf_adiantamento", "vf_devolucao_entrega").forEach {
            assertEquals(listOf(2, 11), filiais("606", UserOriginEnum.EmployeesInfo, it, 2, 11), it)
        }
    }

    @Test
    fun `login interno sem filial no cadastro fica com as do token, e so elas`() {
        assertEquals(listOf(4), filiais("900001", UserOriginEnum.SalePerson, "vf_adiantamento", 4))
        assertEquals(listOf<Int>(), filiais("900001", UserOriginEnum.SalePerson, "cobranca"))
    }

    @Test
    fun `login igual ao cadastro nao le todas as filiais`() {
        assertEquals(listOf(4), filiais("77", UserOriginEnum.SalePerson, "vendedor", 4))
        verify(service, never()).getAll(eq(Branch::class.java), any())
    }

    @Test
    fun `admin ve todas`() {
        assertEquals(listOf(2, 4, 11), filiais("1", UserOriginEnum.EmployeesInfo, "admin", 2))
    }
}
