package br.andrew.sap.controllers

import br.andrew.sap.controllers.authentication.TravaOtpController
import br.andrew.sap.controllers.handler.ControllerAdviceExceptionHandler
import br.andrew.sap.controllers.handler.ParametroInvalidoHandler
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.trava.TravaRegra
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.security.TravaOtpService
import br.andrew.sap.services.security.TravaRegraService
import br.andrew.sap.services.security.liberacao.InMemoryLiberacaoStore
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

/** Pedido invalido ou sem permissao e erro de quem chamou: resposta com o motivo, sem 500 nem alerta no Telegram. */
class RecusaSemAlertaHttpTest {
    private val alerta = mock<TelegramRequestService>()
    private val geral = ControllerAdviceExceptionHandler(mock(), alerta, mock())
    private fun mvc(controller: Any) = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(ParametroInvalidoHandler(geral), geral).build()

    private val otp = TravaOtpService("segredo", 120, 6)
    private val regras = mock<TravaRegraService>().also {
        whenever(it.ativa(any())).doReturn(null)
        whenever(it.ativa("INADIMPLENCIA_CONTRATO")).doReturn(TravaRegra("INADIMPLENCIA_CONTRATO"))
    }
    private val trava = mvc(TravaOtpController(otp, regras, alerta, LiberacaoContratoService(InMemoryLiberacaoStore(), otp, alerta, 30, 5, 5, 10, 60)))
    private fun usuario(papel: String) = User("9", "Liberador", UserOriginEnum.SalePerson, "lib", "", "", listOf(), listOf(papel))

    @Test fun `codigo de liberacao com pedido invalido - 400 com o motivo`() {
        mapOf("regra=INADIMPLENCIA_CONTRATO&contrato=658&vencimento=2020-01-01" to "O novo vencimento não pode estar no passado",
            "regra=INADIMPLENCIA_CONTRATO" to "Informe o contrato: o codigo da regra INADIMPLENCIA_CONTRATO so vale para um contrato",
            "regra=X" to "Regra 'X' inexistente ou inativa. Cadastre ou ative em Configuracoes > Regras de Trava.").forEach { (consulta, motivo) ->
            trava.perform(get("/trava/otp?$consulta").principal(usuario("admin"))).andExpect(status().isBadRequest).andExpect(jsonPath("$.mensagem").value(motivo))
        }
        verifyNoInteractions(alerta)
    }

    @Test fun `codigo de liberacao sem o papel da regra - 403 com o motivo`() {
        trava.perform(get("/trava/otp?regra=INADIMPLENCIA_CONTRATO&contrato=658").principal(usuario("vendedor")))
            .andExpect(status().isForbidden).andExpect(jsonPath("$.mensagem").value("Sem permissao para gerar codigo de liberacao desta regra"))
        verifyNoInteractions(alerta)
    }

    @Test fun `codigo de liberacao sem saber quem e a pessoa - 409 com o motivo`() {
        trava.perform(get("/trava/otp?regra=INADIMPLENCIA_CONTRATO&contrato=658").principal(usuario("admin").also { it.vinculoVendedorFalhou = true }))
            .andExpect(status().isConflict).andExpect(jsonPath("$.mensagem").value(org.hamcrest.Matchers.startsWith("Não foi possível confirmar o seu cadastro")))
        verifyNoInteractions(alerta)
    }

    @RestController class Rotas {
        @GetMapping("/lista") fun lista(@RequestParam idContrato: Int) = "$idContrato"
        @GetMapping("/pdf", produces = ["application/pdf"]) fun pdf(@RequestParam id: Int) = byteArrayOf(id.toByte())
        @GetMapping("/item/{id}") fun item(@PathVariable id: Int) = "$id"
    }

    @RestController class ComTratamentoProprio {
        @GetMapping("/proprio") fun ler(@RequestParam id: Int) = "$id"
        @ExceptionHandler(MethodArgumentTypeMismatchException::class) fun invalido() = org.springframework.http.ResponseEntity.badRequest().body("do controller")
    }

    @Test fun `numero invalido na consulta - 400 com o nome do parametro e sem o valor`() {
        listOf("/lista?idContrato=null" to "idContrato", "/pdf?id=x" to "id").forEach { (rota, nome) ->
            mvc(Rotas()).perform(get(rota)).andExpect(status().isBadRequest).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.mensagem").value("Valor inválido para o parâmetro '$nome'."))
        }
        verifyNoInteractions(alerta)
    }

    @Test fun `no caminho da rota nada muda, e o tratamento do controller vale antes`() {
        mvc(Rotas()).perform(get("/item/x")).andExpect(status().isInternalServerError)
        verify(alerta).send(any(), any())
        mvc(ComTratamentoProprio()).perform(get("/proprio?id=x")).andExpect(status().isBadRequest).andExpect(content().string("do controller"))
    }
}
