package br.andrew.sap.infrastructure.log

import br.andrew.sap.infrastructure.configurations.CaminhoServiceLayer
import ch.qos.logback.classic.pattern.MessageConverter
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import org.springframework.boot.logging.logback.ExtendedWhitespaceThrowableProxyConverter
import org.springframework.boot.logging.logback.WhitespaceThrowableProxyConverter

/*
 * O Spring poe o endereco da chamada na mensagem das excecoes dele, com a chave do registro (codigo de cliente, documento). Mascarar aqui,
 * na saida do log, cobre toda linha que registra uma excecao. Ligados em logback-spring.xml.
 */

class MensagemSemChaveSap : MessageConverter() {
    override fun convert(event: ILoggingEvent): String? = super.convert(event)?.let(CaminhoServiceLayer::mascararTexto)
}

class ErroSemChaveSap : WhitespaceThrowableProxyConverter() {
    override fun throwableProxyToString(tp: IThrowableProxy): String = CaminhoServiceLayer.mascararTexto(super.throwableProxyToString(tp))
}

class ErroDetalhadoSemChaveSap : ExtendedWhitespaceThrowableProxyConverter() {
    override fun throwableProxyToString(tp: IThrowableProxy): String = CaminhoServiceLayer.mascararTexto(super.throwableProxyToString(tp))
}
