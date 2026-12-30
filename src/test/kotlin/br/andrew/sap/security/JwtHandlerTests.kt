package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.jwt.JwtHandler
import br.andrew.sap.infrastructure.security.jwt.JwtSecretBean
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.springframework.security.core.authority.SimpleGrantedAuthority

class JwtHandlerTests {

    val service = JwtHandler(JwtSecretBean("segredo-ficticio-usado-somente-nos-testes"))

    @Test
    fun testaTokenInicial(){
        val authorities = listOf("admin")
        val userInput = User("id-windson","windson",UserOriginEnum.EmployeesInfo,
            "windson","","",listOf(),authorities)
        val tokenOutput = service.getToken(userInput)
        val userOutput = service.getUser(tokenOutput.token)

        Assertions.assertEquals(userInput.id, userOutput.id)
        Assertions.assertEquals(userInput.name, userOutput.name)
        Assertions.assertEquals(userInput.authorities.size, userOutput.authorities.size)
    }
}