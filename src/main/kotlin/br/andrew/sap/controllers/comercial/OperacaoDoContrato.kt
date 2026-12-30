package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoStore
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
import br.andrew.sap.services.comercial.operacao.SituacaoOperacao
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

// Common to the endpoints that queue a contract operation and let the screen follow it.

/** State of an operation of this contract (and [tipo], when given); any other id is 404. */
internal fun ExecutorOperacoesVendaFutura.doContrato(operacao: String, contrato: Int, tipo: String? = null): OperacaoVendaFutura =
    consultar(operacao)?.takeIf { it.contrato == contrato && (tipo == null || it.tipo == tipo) }
        ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Operação não encontrada")

private val CHAVE = Regex("[A-Za-z0-9-]{8,64}")

internal fun exigirChave(chave: String) = require(chave.matches(CHAVE)) { "Chave da operação inválida" }

/** Stores the signature of the body with the client key: the same key with another body does not run ([conflito], 409). */
internal fun OperacaoStore.reservarChave(operacao: String, contrato: Int, assinatura: String, usuario: User, conflito: String) {
    val registro = OperacaoVendaFutura("$operacao:pedido", assinatura, contrato, SituacaoOperacao.CONCLUIDO, usuario.name ?: usuario.userName)
    if (criar(registro)) return
    val anterior = checkNotNull(buscar(registro.id)) { "Não foi possível verificar a chave da operação" }
    check(anterior.tipo == assinatura && anterior.contrato == contrato) { conflito }
}
