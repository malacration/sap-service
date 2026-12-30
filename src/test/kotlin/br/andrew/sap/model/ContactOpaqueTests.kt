package br.andrew.sap.model

import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import br.andrew.sap.model.cadastro.ContactOpaque

class ContactOpaqueTests {

    @Test
    fun emailTest(){
        val entrada = "exemplo@example.com"
        val resultt = "e***plo@example.com"
        val saida = ContactOpaque(entrada)
        Assertions.assertEquals(resultt.length,entrada.length)
        Assertions.assertEquals(resultt,saida.contato)
    }

    @Test
    fun telefoneTest(){
        val entrada = "699990666"
        val resultt = "699***666"
        val saida = ContactOpaque(entrada)
        Assertions.assertEquals(resultt,saida.contato)
    }

    @Test
    fun telefoneComParente(){
        val entrada = "(69)9990666"
        val resultt = "699***666"
        val saida = ContactOpaque(entrada)
        Assertions.assertEquals(resultt,saida.contato)
    }

    @Test
    fun telefoneComTraco(){
        val entrada = "(69)99999-0666"
        val resultt = "699*****666"
        val saida = ContactOpaque(entrada)
        Assertions.assertEquals(resultt,saida.contato)
    }
}