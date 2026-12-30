package br.andrew.sap.services

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.OtpCpfCnpj
import br.andrew.sap.services.security.OneTimePassword
import br.andrew.sap.services.security.OneTimePasswordService
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import java.util.Date


@SpringBootTest
class OneTimePasswordServiceTest {

    @Autowired
    var service : OneTimePasswordService? = null

    @Autowired
    @Value("\${otp.ttl:10}")
    var ttl : Int = 10

    @Test
    fun checkRecoveryTest(){
        val key = "cpf"
        val otp = service!!.getOneTimePassword(key)
        Assertions.assertEquals(6, otp.codigo.length)
        Assertions.assertEquals(true,service!!.checkPassword(key,otp.passwrod))
    }

    @Test
    fun `codigo mantem os zeros a esquerda e o digitado confere`(){
        val otp = OneTimePassword(1234, Date())
        Assertions.assertEquals("001234", otp.codigo)
        Assertions.assertEquals(otp.passwrod, JacksonMappers.kotlin().readValue("""{"cpfCnpj":"1","otp":"001234"}""", OtpCpfCnpj::class.java).otp)
    }

    @Test
    fun checkRecoveryFailTest(){
        val key = "cpf2"
        service!!.getOneTimePassword(key)
        Assertions.assertEquals(false,service!!.checkPassword(key,12354))
    }

    @Test
    fun checkRecoveryFailNoKeyTest(){
        val key = "nokey"
        Assertions.assertEquals(false,service!!.checkPassword(key,12354))
    }
}