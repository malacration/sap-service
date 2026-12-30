package br.andrew.sap.services.comercial.operacao

import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.abstracts.nadaEnviado
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import org.springframework.web.client.HttpServerErrorException

/** Nada desta operacao entrou no SAP: a tela pode descartar a confirmacao e comecar de novo. */
open class OperacaoNaoGravadaException(mensagem: String, cause: Throwable? = null) : IllegalStateException(mensagem, cause), ErroComCodigo {
    override val codigo = "NADA_GRAVADO"
}

/** Parte da operacao ([documentos]) entrou no SAP. Repetir continua de onde parou. */
class OperacaoParcialException(mensagem: String, cause: Throwable? = null, override val documentos: List<DocumentoGerado> = emptyList()) :
    IllegalStateException(mensagem, cause), ErroComCodigo {
    override val codigo = "GRAVADO_PARCIAL"
}

/** A resposta do SAP se perdeu na primeira gravacao: so conferindo la para saber. */
class OperacaoIncertaException(mensagem: String, cause: Throwable? = null) : IllegalStateException(mensagem, cause), ErroComCodigo {
    override val codigo = "RESULTADO_INCERTO"
}

/**
 * O que uma operacao de varios passos ja gravou, para a falha dizer a verdade. Um erro do segundo passo em diante
 * (inclusive BatchRecusadoException, que sozinha significa "nada foi gravado") vira GRAVADO_PARCIAL.
 */
class AndamentoOperacao {
    val documentos = mutableListOf<DocumentoGerado>()
    private var enviando = false

    /**
     * Uma gravacao no SAP. Enquanto ela roda, resposta perdida e resultado incerto, e falha antes do envio ([nadaEnviado]) e nada gravado:
     * [acao] que le o SAP depois de gravar precisa tratar a falha dessa leitura.
     */
    fun <T> gravar(acao: () -> T): T {
        enviando = true
        return acao().also { enviando = false }
    }

    fun falha(e: Exception, continuar: String): Exception = when {
        documentos.isNotEmpty() -> OperacaoParcialException("Parte da operação já foi gravada no SAP, " +
            "mas ela não terminou: ${e.message ?: e.javaClass.simpleName}. $continuar", e, documentos.toList())
        enviando && respostaPerdida(e) -> OperacaoIncertaException(
            "Não foi possível confirmar o resultado no SAP (${e.message}). $continuar", e)
        e is ErroComCodigo -> e
        nadaEnviado(e) -> SapIndisponivelException(e)
        else -> OperacaoNaoGravadaException(e.message ?: "Não foi possível preparar a operação", e)
    }

    companion object {
        fun respostaPerdida(e: Throwable) = LiberacaoContratoService.resultadoIncerto(e) ||
            (!nadaEnviado(e) && generateSequence(e) { it.cause }.take(10).any { it is HttpServerErrorException })
    }
}
