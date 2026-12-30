package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.EmissaoAdiantamentoVendaFuturaService
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoStore
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
import br.andrew.sap.services.comercial.operacao.ResultadoOperacao
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal

data class PedidoEmissaoAssincrona(
    val chave: String,
    val valorConferido: BigDecimal? = null,
)

/** Async issuance uses a client key: retries with the same body follow the same operation. */
@RestController
@RequestMapping("contrato-venda-futura")
class EmissaoAdiantamentosOperacaoController(
    private val emissao: EmissaoAdiantamentoVendaFuturaService,
    private val contratos: ContratoVendaFuturaService,
    private val operacoes: ExecutorOperacoesVendaFutura,
    private val store: OperacaoStore,
) {
    @PostMapping("/{id}/emissao-adiantamentos")
    fun iniciar(@PathVariable id: Int, @RequestBody pedido: PedidoEmissaoAssincrona, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        val usuario = acesso(id, auth)
        exigirChave(pedido.chave)
        val saldo = pedido.valorConferido?.stripTrailingZeros()
        require(saldo == null || (saldo.signum() >= 0 && saldo.precision() <= 18 && saldo.scale() <= 2 && saldo.scale() >= -18)) {
            "Valor conferido inválido"
        }
        val idOperacao = "emissao-adiantamentos:$id:${pedido.chave}"
        store.reservarChave(idOperacao, id, "saldo:${saldo?.toPlainString() ?: "ausente"}", usuario,
            "Esta chave já foi usada com outro saldo confirmado")
        return VinculoAdiantamentoController.resposta(operacoes.iniciarComResultado(idOperacao, TIPO, id, usuario.name ?: usuario.userName) {
            emissao.emitir(id, saldo, idOperacao).let { ResultadoOperacao(it.documentos, it.avisos) }
        })
    }

    @GetMapping("/{id}/emissao-adiantamentos/operacoes/{operacao}")
    fun operacao(@PathVariable id: Int, @PathVariable operacao: String, auth: Authentication): OperacaoVendaFutura {
        acesso(id, auth)
        return operacoes.doContrato(operacao, id, TIPO)
    }

    private fun acesso(id: Int, auth: Authentication): User = AcessoContratoVendaFutura.exigirEmissao(contratos, id, auth)

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("message" to e.message))

    @ExceptionHandler(IllegalStateException::class)
    fun conflito(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("message" to e.message))

    companion object { const val TIPO = "EMISSAO_ADIANTAMENTOS" }
}
