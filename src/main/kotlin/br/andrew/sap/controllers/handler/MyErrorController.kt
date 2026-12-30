package br.andrew.sap.controllers.handler

import br.andrew.sap.model.sap.sistema.SapError
import br.andrew.sap.model.telegram.TipoMensagem
import br.andrew.sap.services.integracao.TelegramRequestService
import brave.Tracer
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.servlet.NoHandlerFoundException
import java.util.*

class MyErrorController(val tracer: Tracer, val telegram: TelegramRequestService) : ErrorController {

    val log = LoggerFactory.getLogger(MyErrorController::class.java)

    fun getCurrentTrace(): String {
        try{
            return tracer.currentSpan().context().spanIdString()
        }catch (e : Throwable){
            log.error("Erro ao gerar trace ID",e)
            return "SEM TRACE ID"
        }
    }
    @RequestMapping("/error",produces = ["application/json"])
    fun handleError(request: HttpServletRequest, t : Throwable): ResponseEntity<ErroDto> {
        if(t is NoHandlerFoundException){
            if(t.requestURL == "/favicon.ico")
                return ResponseEntity.notFound().build()
        }
        val traceId = getCurrentTrace()
        UzziPayErrorCauseTranslator.tokenFailureMessage(t)?.let { message ->
            log.warn("Falha na autenticação da UzziPay. Trace ID: {}", traceId)
            return response(HttpStatus.SERVICE_UNAVAILABLE.value(), ErroDto(message, traceId))
        }
        val sapMessage = (t as? HttpClientErrorException)?.let { exception ->
            try {
                exception.getResponseBodyAs(SapError::class.java)?.error?.message?.value
            } catch (_: RuntimeException) {
                null
            }
        }
        val httpErrorWithoutSapMessage = t is HttpClientErrorException && sapMessage == null
        val message = if (httpErrorWithoutSapMessage) null else t.message
        if (t is HttpClientErrorException && sapMessage == null) {
            // a mensagem da exceção traz o corpo da resposta: vão só o tipo, o status e a pilha
            log.error("Erro HTTP {} sem mensagem SAP. Trace ID: {}", t.statusCode.value(), traceId,
                RuntimeException(t.javaClass.name).also { it.stackTrace = t.stackTrace })
        } else {
            log.error("Error controller", t)
        }
        val status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)
        val statusCode  = status?.toString()?.toIntOrNull() ?: 500
        val erro = if(statusCode == HttpStatus.FORBIDDEN.value())
            ErroDto("Acesso Negado",traceId)
        else if(statusCode == HttpStatus.NOT_FOUND.value())
            if (httpErrorWithoutSapMessage) ErroDto("Pagina Não encontrada", traceId)
            else ErroDto(message ?: "Pagina Não encontrada", traceId, t)
        else if(httpErrorWithoutSapMessage)
            ErroDto("Erro inesperado", traceId)
        else
            ErroDto(sapMessage ?: message ?: "Erro inesperado",traceId,t,UzziPayErrorCauseTranslator.causeBy(t))

        telegram.send(message ?: "Sem mensagem", TipoMensagem.erros)

        return response(statusCode, erro)
    }

    private fun response(statusCode: Int, erro: ErroDto): ResponseEntity<ErroDto> =
        ResponseEntity
            .status(statusCode)
            .header("error", "[${erro.traceId}]")
            .header("info", "[${erro.traceId}]")
            .header("traceId", erro.traceId)
            .body(erro)

    private fun getTraceParameter(request: HttpServletRequest): Boolean {
        val parameter = request.getParameter("trace") ?: return false
        return "false" != parameter.lowercase(Locale.getDefault())
    }
}
