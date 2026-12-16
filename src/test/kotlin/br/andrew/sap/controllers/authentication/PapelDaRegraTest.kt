package br.andrew.sap.controllers.authentication

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.trava.TravaRegra
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PapelDaRegraTest {

    private fun usuario(vararg roles: String) =
        User("1", "Fulano", UserOriginEnum.SalePerson, "fulano", "", "", listOf(), roles.toList())

    @Test
    fun `trava da TN sem papel continua com liberacao_trava`() {
        val custo = TravaRegra("CUSTO")
        assertEquals("liberacao_trava", PapelDaRegra.exigido(custo))
        assertTrue(PapelDaRegra.podeGerar(usuario("liberacao_trava"), custo))
        assertFalse(PapelDaRegra.podeGerar(usuario("vendedor"), custo))
    }

    @Test
    fun `papel do catalogo vale para a regra`() {
        val deposito = TravaRegra("DEPOSITO", U_Papel = "logistica")
        assertTrue(PapelDaRegra.podeGerar(usuario("logistica"), deposito))
        assertFalse(PapelDaRegra.podeGerar(usuario("liberacao_trava"), deposito))
    }

    @Test
    fun `regras de contrato tem papel proprio e nunca aceitam liberacao_trava`() {
        val frete = TravaRegra("FRETE_TROCA")
        assertEquals("otp_frete_digitacao", PapelDaRegra.exigido(frete))
        assertFalse(PapelDaRegra.podeGerar(usuario("liberacao_trava"), frete))
        assertTrue(PapelDaRegra.podeGerar(usuario("otp_frete_digitacao"), frete))
        assertFalse(PapelDaRegra.podeGerar(usuario("otp_frete_digitacao"), TravaRegra("DESCONTO_CONTRATO")))

        // nem se alguem cadastrar liberacao_trava no U_Papel
        val mal = TravaRegra("INADIMPLENCIA_CONTRATO", U_Papel = "liberacao_trava")
        assertEquals("libera_inadimplencia_contrato", PapelDaRegra.exigido(mal))
    }

    @Test
    fun `admin gera tudo`() {
        listOf("CUSTO", "FRETE_TROCA", "DESCONTO_CONTRATO", "INADIMPLENCIA_CONTRATO").forEach {
            assertTrue(PapelDaRegra.podeGerar(usuario("admin"), TravaRegra(it)))
        }
    }
}
