package br.andrew.sap.controllers.comercial

import br.andrew.sap.controllers.handler.ControllerAdviceExceptionHandler
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.comercial.SobraAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.diagnostico.DiagnosticoVendaFuturaService
import br.andrew.sap.services.comercial.sanitizacao.SanitizacaoContratoService
import br.andrew.sap.services.integracao.TelegramRequestService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/** Pela rota: o handler global respondia 500 e alertava no Telegram quando quem nao e admin abria estas telas. */
class RecusaTelasAdminHttpTest {
    private val telegram = mock<TelegramRequestService>()
    private val diagnostico = mock<DiagnosticoVendaFuturaService>()
    private val sobras = mock<SobraAdiantamentoVendaFuturaService>()
    private val sanitizacao = mock<SanitizacaoContratoService>()
    private val statusContrato = mock<StatusContratoVendaFuturaService>()
    private val mvc = MockMvcBuilders.standaloneSetup(DiagnosticoVendaFuturaController(diagnostico),
        SobraAdiantamentoVendaFuturaController(sobras, br.andrew.sap.services.comercial.leiturasDeTeste()), SanitizacaoContratoController(sanitizacao, statusContrato))
        .setControllerAdvice(VendaFuturaStatusHandler(), ControllerAdviceExceptionHandler(mock(), telegram, mock())).build()
    private val vendedor = User("7", "Fulano", UserOriginEnum.SalePerson, "v", "", "", listOf(2), listOf("vendedor"))

    @Test
    fun `quem nao e admin recebe 403 com a mensagem, sem alerta`() {
        listOf(get("/diagnostico-venda-futura"), get("/contrato-venda-futura/100/sobras-adiantamento"),
            get("/sanitizacao-contratos/previa"), post("/sanitizacao-contratos/status/aplicar/100")).forEach {
            mvc.perform(it.principal(vendedor)).andExpect(status().isForbidden)
                .andExpect(jsonPath("$.mensagem").value("Você não tem permissão para acessar este recurso."))
        }
        verifyNoInteractions(telegram, diagnostico, sobras, sanitizacao, statusContrato)
    }
}
