package br.andrew.sap.services.rastreio

import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.cadastro.ContatoColaborador
import br.andrew.sap.services.cadastro.EmployeesInfoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class IdentidadePortalTest {
    private val colaboradores = mock<EmployeesInfoService>()
    private val service = IdentidadePortalService(colaboradores)

    private fun sso(empId: Int, slp: Int?, username: String = "12345678900", email: String? = "12345678900") =
        User((slp ?: empId).toString(), "Fulano", if (slp != null) UserOriginEnum.SalePerson else UserOriginEnum.EmployeesInfo,
            username, email, bussinesPlace = listOf(2)).also { it.employeeId = empId; it.salesPersonCode = slp }

    @Test
    fun `login SSO separa colaborador e vendedor e descarta e-mail que e CPF`() {
        val id = IdentidadePortal.doLogin(sso(123, 45))
        assertEquals("12345678900", id.usuario)
        assertEquals(123, id.empId)
        assertEquals(45, id.slpCode)
        assertNull(id.email)
        assertEquals("E123/V45", id.codigoSap)
    }

    @Test
    fun `login interno usa o e-mail do login como usuario e o id conforme a origem`() {
        val vendedor = User("45", "Fulano", UserOriginEnum.SalePerson, "45", "fulano@empresa.com.br", bussinesPlace = listOf())
        val id = IdentidadePortal.doLogin(vendedor)
        assertEquals("fulano@empresa.com.br", id.usuario)
        assertEquals(45, id.slpCode)
        assertNull(id.empId)
        val semEmail = IdentidadePortal.doLogin(User("9", " ", UserOriginEnum.EmployeesInfo, "null", "null", bussinesPlace = listOf()))
        assertEquals("9", semEmail.usuario)
        assertEquals("Usuário do portal (E9)", semEmail.nome)
        // SSO sem nome: o nome nao vira o CPF do login
        val cpf = IdentidadePortal.doLogin(User("45", "", UserOriginEnum.SalePerson, "12345678900", bussinesPlace = listOf()))
        assertEquals("Usuário do portal (V45)", cpf.nome)
        assertEquals("12345678900", cpf.usuario)
        assertEquals(9, semEmail.empId)
        assertNull(semEmail.email)
    }

    @Test
    fun `codigo SAP vai e volta`() {
        assertEquals(123 to 45, IdentidadePortal.lerCodigoSap("E123/V45"))
        assertEquals(null to 7, IdentidadePortal.lerCodigoSap("V7"))
        assertEquals(null to null, IdentidadePortal.lerCodigoSap(null))
        assertNull(IdentidadePortal("x", "x").codigoSap)
    }

    @Test
    fun `e-mail valido so com arroba, dominio e ate 100 caracteres`() {
        assertEquals("a@b.com", IdentidadePortal.emailValido(" a@b.com "))
        listOf(null, "", "null", "12345678900", "a b@c.com", "a@b", "x".repeat(95) + "@b.com").forEach {
            assertNull(IdentidadePortal.emailValido(it), it)
        }
    }

    @Test
    fun `resolver completa o colaborador do vendedor e prefere o e-mail do cadastro`() {
        whenever(colaboradores.getEmployeeIdBySalesPersonCode(45)) doReturn 123
        whenever(colaboradores.getContatoByEmployeeId(123)) doReturn ContatoColaborador("Fulano de Tal", "fulano@empresa.com.br")
        val login = User("45", "Fulano", UserOriginEnum.SalePerson, "12345678900", "outro@example.com", bussinesPlace = listOf())
        val id = service.resolver(login)
        assertEquals(123, id.empId)
        assertEquals(45, id.slpCode)
        assertEquals("fulano@empresa.com.br", id.email)
    }

    @Test
    fun `sem e-mail no cadastro fica o do login e falha no SAP fica so com o login`() {
        whenever(colaboradores.getContatoByEmployeeId(123)) doReturn ContatoColaborador("Fulano", null)
        assertEquals("fulano@example.com", service.resolver(sso(123, null, email = "fulano@example.com")).email)

        whenever(colaboradores.getEmployeeIdBySalesPersonCode(45)).thenThrow(RuntimeException("SAP fora"))
        val id = service.resolver(sso(123, 45).also { it.employeeId = null })
        assertNull(id.empId)
        assertEquals(45, id.slpCode)
    }

    @Test
    fun `vendedor sem colaborador unico fica sem empId`() {
        whenever(colaboradores.getEmployeeIdBySalesPersonCode(45)) doReturn null
        val login = User("45", "Fulano", UserOriginEnum.SalePerson, "45", "fulano@empresa.com.br", bussinesPlace = listOf())
        val id = service.resolver(login)
        assertNull(id.empId)
        assertEquals("fulano@empresa.com.br", id.email)
        verify(colaboradores, never()).getContatoByEmployeeId(org.mockito.kotlin.any())
    }

    @Test
    fun `criador do documento vem dos campos do portal com o nome do cadastro`() {
        whenever(colaboradores.getContatoByEmployeeId(123)) doReturn ContatoColaborador("Fulano de Tal", "fulano@empresa.com.br")
        val criador = service.criadorDe(CamposPortal(criadoPor = "12345678900", criadoSap = "E123/V45", criadoEmail = "f@empresa.com.br"))!!
        assertEquals("Fulano de Tal", criador.nome)
        assertEquals("12345678900", criador.usuario)
        assertEquals(123, criador.empId)
        assertEquals(45, criador.slpCode)
        assertEquals("f@empresa.com.br", criador.email)
        assertNull(service.criadorDe(CamposPortal()))
        assertEquals("Usuário do portal (V7)", service.criadorDe(CamposPortal(criadoPor = "v7", criadoSap = "V7"))!!.nome)
    }

    @Test
    fun `criador sem cadastro, com falha na consulta ou com nome vazio nunca tem o login como nome`() {
        whenever(colaboradores.getContatoByEmployeeId(5)).thenThrow(IllegalStateException("SAP fora"))
        whenever(colaboradores.getContatoByEmployeeId(6)) doReturn ContatoColaborador(" ", null)
        whenever(colaboradores.getContatoByEmployeeId(8)) doReturn ContatoColaborador("123.456.789-00", null)
        listOf("E5/V1" to "Usuário do portal (E5/V1)", "E6" to "Usuário do portal (E6)", "E8" to "Usuário do portal (E8)",
            "V7" to "Usuário do portal (V7)", null to "Usuário do portal").forEach { (sap, nome) ->
            val criador = service.criadorDe(CamposPortal(criadoPor = "12345678900", criadoSap = sap))!!
            assertEquals(nome, criador.nome, sap)
            assertEquals("12345678900", criador.usuario)
        }
    }

    @Test
    fun `nome que contem o login ou um CPF ou CNPJ, formatado ou nao, nao serve de nome`() {
        val identificam = listOf(
            "Maria 12345678900" to "12345678900",
            "Maria 123.456.789-00" to "12345678900",
            "Maria 123 456 789 00" to "12345678900",
            "Maria (123.456.789-00)" to "outro.login",
            "Loja 12.345.678/0001-90" to "outro.login",
            "Joao joao.silva@empresa.com.br" to "joao.silva@empresa.com.br",
            "JOAO.SILVA - vendas" to "joao.silva",
            "12345678900" to "12345678900",
            "123.456.789-00" to null,
            "" to "x",
        )
        identificam.forEach { (nome, login) -> assertEquals(true, IdentidadePortal.nomeIdentifica(nome, login), "$nome / $login") }
        listOf("Maria da Silva" to "12345678900", "Joao Silva" to "joao.silva", "Loja 2" to "12345678900",
            "Ana Paula" to "ap@empresa.com.br").forEach { (nome, login) ->
            assertEquals(false, IdentidadePortal.nomeIdentifica(nome, login), "$nome / $login")
        }
        assertEquals("solicitada por Maria ***; liberada por Joao ***",
            IdentidadePortal.ocultarDocumentos("solicitada por Maria 123.456.789-00; liberada por Joao 12.345.678/0001-90"))
    }

    @Test
    fun `nome do Keycloak com o CPF do login embutido cai no nome neutro`() {
        val user = User("45", "Maria 123.456.789-00", UserOriginEnum.SalePerson, "12345678900", null, bussinesPlace = listOf())
            .also { it.salesPersonCode = 45 }
        assertEquals("Usuário do portal (V45)", IdentidadePortal.doLogin(user).nome)
    }
}
