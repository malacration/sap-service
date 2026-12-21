package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.devolucao.DevolucaoEntregaVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.PreviaDivergenteException
import br.andrew.sap.services.comercial.devolucao.v2.PedidoDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.PreviaDevolucaoEntrega
import br.andrew.sap.services.comercial.operacao.ErroComCodigo
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoStore
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
import br.andrew.sap.services.comercial.operacao.SituacaoOperacao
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
import org.springframework.web.server.ResponseStatusException

/**
 * Devolucao de nota de entrega de venda futura pelo portal (papel vf_devolucao_entrega ou admin, e
 * filial da nota):
 *  - GET  {contrato}/entregas/{nota}/devolucao/previa   cabecalho, linhas, apropriacao e bloqueios gerais;
 *  - POST {contrato}/entregas/{nota}/devolucao/previa   a mesma previa com a selecao (valor estimado e assinatura);
 *  - POST {contrato}/entregas/{nota}/devolucoes          enfileira (202 + operacao; 200 se ja concluida);
 *  - GET  {contrato}/entregas/operacoes/{operacao}       estado da operacao (avisos; codigo PREVIA_DIVERGENTE).
 *
 * Idempotencia: a operacao e "devolucao-entrega:{nota}:{chave}". A mesma chave com outro conteudo e
 * conflito (409), para um reenvio nunca virar uma segunda devolucao diferente. A confirmacao leva a
 * assinatura da previa (previaEsperada); sem ela, 409 PREVIA_DIVERGENTE.
 */
@RestController
@RequestMapping("contrato-venda-futura")
class DevolucaoEntregaVendaFuturaController(
    private val service: DevolucaoEntregaVendaFuturaService,
    private val operacoes: ExecutorOperacoesVendaFutura,
    private val store: OperacaoStore,
) {

    @GetMapping("/{contrato}/entregas/{nota}/devolucao/previa")
    fun previa(@PathVariable contrato: Int, @PathVariable nota: Int, auth: Authentication): PreviaDevolucaoEntrega =
        service.previa(contrato, nota, exigirPapel(auth))

    @PostMapping("/{contrato}/entregas/{nota}/devolucao/previa")
    fun previaSelecao(@PathVariable contrato: Int, @PathVariable nota: Int, @RequestBody pedido: PedidoDevolucaoEntrega,
                      auth: Authentication): PreviaDevolucaoEntrega =
        service.previa(contrato, nota, exigirPapel(auth), pedido)

    @PostMapping("/{contrato}/entregas/{nota}/devolucoes")
    fun devolver(@PathVariable contrato: Int, @PathVariable nota: Int, @RequestBody pedido: PedidoDevolucaoEntrega,
                 auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        val usuario = exigirPapel(auth)
        require(pedido.chave.matches(Regex("[A-Za-z0-9-]{8,64}"))) { "Chave da operacao invalida" }
        require(pedido.linhas.isNotEmpty()) { "Informe a quantidade a devolver em pelo menos uma linha" }
        if (pedido.previaEsperada == null)
            throw PreviaDivergenteException("A confirmação veio sem a prévia; abra a devolução de novo.")
        val id = "devolucao-entrega:$nota:${pedido.chave}"
        reservarChave(id, contrato, pedido, usuario)
        return VinculoAdiantamentoController.resposta(operacoes.iniciarComResultado(id, TIPO, contrato, usuario.name ?: usuario.userName) {
            service.executar(contrato, nota, pedido, id, usuario)
        })
    }

    @GetMapping("/{contrato}/entregas/operacoes/{operacao}")
    fun operacao(@PathVariable contrato: Int, @PathVariable operacao: String, auth: Authentication): OperacaoVendaFutura {
        exigirPapel(auth)
        val estado = operacoes.consultar(operacao)
        if (estado == null || estado.contrato != contrato || estado.tipo != TIPO)
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Operacao nao encontrada")
        return estado
    }

    /** Guarda a assinatura do corpo junto da chave: mesma chave com corpo diferente nao roda. */
    private fun reservarChave(id: String, contrato: Int, pedido: PedidoDevolucaoEntrega, usuario: User) {
        val registro = OperacaoVendaFutura("$id:pedido", assinatura(pedido), contrato, SituacaoOperacao.CONCLUIDO,
            usuario.name ?: usuario.userName)
        if (store.criar(registro)) return
        val anterior = store.buscar(registro.id)
        if (anterior != null && anterior.tipo != registro.tipo)
            throw IllegalStateException("Esta confirmacao ja foi usada com outras quantidades; abra a devolucao de novo")
    }

    private fun exigirPapel(auth: Authentication): User {
        if (!DevolucaoEntregaVendaFuturaService.podeEmitir(auth))
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        return auth as User
    }

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("message" to e.message))

    @ExceptionHandler(IllegalStateException::class)
    fun conflito(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("message" to e.message, "codigo" to (e as? ErroComCodigo)?.codigo).filterValues { it != null })

    companion object {
        const val TIPO = "DEVOLUCAO_ENTREGA"

        /** Conteudo canonico do pedido: linhas e lotes ordenados, quantidades sem zeros a direita, e a previa confirmada. */
        internal fun assinatura(pedido: PedidoDevolucaoEntrega): String = buildString {
            pedido.linhas.sortedBy { it.linha }.forEach { linha ->
                append(linha.linha).append('=').append(linha.item).append(':').append(linha.quantidade.stripTrailingZeros().toPlainString())
                linha.lotes.sortedBy { it.lote }.forEach { append('[').append(it.lote).append(':').append(it.quantidade.stripTrailingZeros().toPlainString()).append(']') }
                append(';')
            }
            append("previa=").append(pedido.previaEsperada?.assinatura ?: "-")
        }.let { br.andrew.sap.services.comercial.devolucao.v2.PlanoApropriacao.hash(it) }
    }
}
