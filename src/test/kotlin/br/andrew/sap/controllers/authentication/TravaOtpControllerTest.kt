package br.andrew.sap.controllers.authentication

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.trava.TravaRegra
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.security.TravaOtpService
import br.andrew.sap.services.security.TravaRegraService
import br.andrew.sap.services.security.liberacao.InMemoryLiberacaoStore
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.web.server.ResponseStatusException

class TravaOtpControllerTest {

    private val otp = TravaOtpService("segredo", 120, 6)
    private val store = InMemoryLiberacaoStore()
    private val regras = mock<TravaRegraService>().also {
        whenever(it.ativa(any())).doReturn(null)
        whenever(it.ativa("CUSTO")).doReturn(TravaRegra("CUSTO"))
        whenever(it.ativa("FRETE_TROCA")).doReturn(TravaRegra("FRETE_TROCA", U_Papel = "otp_frete_digitacao"))
        whenever(it.listar(false)).doReturn(listOf(TravaRegra("CUSTO"), TravaRegra("FRETE_TROCA"), TravaRegra("DESCONTO_CONTRATO")))
    }
    private val telegram = mock<TelegramRequestService>()
    private val liberacao = LiberacaoContratoService(store, otp, telegram, 30, 5, 5, 10, 60)
    private val controller = TravaOtpController(otp, regras, telegram, liberacao)

    private fun usuario(vararg roles: String) =
        User("9", "Liberador", UserOriginEnum.SalePerson, "lib", "", "", listOf(), roles.toList())

    @Test
    fun `trava da TN gera codigo sem vinculo, como antes`() {
        val r = controller.gerar("custo", null, null, null, null, usuario("liberacao_trava"))
        assertEquals(otp.gerar("CUSTO"), r.codigo)
        assertNull(r.contrato)
    }

    @Test
    fun `regra de contrato exige o contrato e registra quem gerou`() {
        assertThrows<IllegalArgumentException> { controller.gerar("FRETE_TROCA", null, null, java.math.BigDecimal.ONE, null, usuario("otp_frete_digitacao")) }

        val r = controller.gerar("FRETE_TROCA", 658, null, java.math.BigDecimal.ONE, null, usuario("otp_frete_digitacao"))
        assertEquals(otp.gerar("FRETE_TROCA", otp.janelaAtual(), "658"), r.codigo)
        assertEquals(658, r.contrato)
        assertEquals("9", store.emissoes.values.single().geradoPorId)
    }

    @Test
    fun `liberacao_trava nao gera regra de contrato`() {
        assertThrows<ResponseStatusException> { controller.gerar("FRETE_TROCA", 658, null, java.math.BigDecimal.ONE, null, usuario("liberacao_trava")) }
        assertTrue(store.emissoes.isEmpty())
    }

    @Test
    fun `regra inativa ou inexistente e recusada`() {
        assertThrows<Exception> { controller.gerar("DESCONTO_CONTRATO", 658, null, null, null, usuario("admin")) }
    }

    @Test
    fun `lista so as regras que o usuario pode gerar`() {
        assertEquals(listOf("FRETE_TROCA"), controller.permitidas(usuario("otp_frete_digitacao")).map { it.codigo })
        assertEquals(listOf("CUSTO"), controller.permitidas(usuario("liberacao_trava")).map { it.codigo })
        val admin = controller.permitidas(usuario("admin"))
        assertEquals(3, admin.size)
        assertTrue(admin.single { it.codigo == "DESCONTO_CONTRATO" }.aceitaLimite)
        assertTrue(admin.single { it.codigo == "FRETE_TROCA" }.vinculaContrato)
    }
}
