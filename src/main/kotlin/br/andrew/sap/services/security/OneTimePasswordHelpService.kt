package br.andrew.sap.services.security

import java.security.SecureRandom
import java.util.function.Supplier

class OneTimePasswordHelpService {
    companion object {
        const val LENGTH = 6
    }


    fun createRandomOneTimePassword(): Supplier<Int> {
        return Supplier<Int> {
            val random = SecureRandom()
            val oneTimePassword = StringBuilder()
            for (i in 0 until LENGTH) {
                val randomNumber: Int = random.nextInt(10)
                oneTimePassword.append(randomNumber)
            }
            oneTimePassword.toString().trim { it <= ' ' }.toInt()
        }
    }
}