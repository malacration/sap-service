package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.LeiturasContratoNoPrazo
import br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.devolucao.DevolucaoEntregaVendaFuturaService
import br.andrew.sap.services.comercial.devolucao.PreviaDivergenteException
import br.andrew.sap.services.comercial.devolucao.v2.PedidoDevolucaoEntrega
import br.andrew.sap.services.comercial.devolucao.v2.PreviaDevolucaoEntrega
import br.andrew.sap.services.comercial.operacao.ErroComCodigo
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoStore
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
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
 *  - POST {contrato}/entregas/{nota}/devolucao/previa   previa da selecao (valor estimado, bloqueios e assinatura);
 *  - POST {contrato}/entregas/{nota}/devolucoes          enfileira (202 + operacao; 200 se ja concluida);
 *  - GET  {contrato}/entregas/{nota}/devolucao/pendente  a que o portal gravou e nao terminou (204 = nenhuma);
 *  - POST {contrato}/entregas/{nota}/devolucao/concluir  termina a pendente, de qualquer usuario ou navegador (202 + operacao);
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
    private val leituras: LeiturasContratoNoPrazo,
) {

    @PostMapping("/{contrato}/entregas/{nota}/devolucao/previa")
    fun previaSelecao(@PathVariable contrato: Int, @PathVariable nota: Int, @RequestBody pedido: PedidoDevolucaoEntrega,
                      auth: Authentication): PreviaDevolucaoEntrega {
        val usuario = exigirPapel(auth)
        return leituras.contrato("previa-devolucao", contrato, listOf(nota, LeiturasContratoNoPrazo.recorte(usuario), pedido)) {
            service.previa(contrato, nota, usuario, pedido)
        }
    }

    @PostMapping("/{contrato}/entregas/{nota}/devolucoes")
    fun devolver(@PathVariable contrato: Int, @PathVariable nota: Int, @RequestBody pedido: PedidoDevolucaoEntrega,
                 auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        val usuario = exigirPapel(auth)
        exigirChave(pedido.chave)
        require(pedido.linhas.isNotEmpty()) { "Informe a quantidade a devolver em pelo menos uma linha" }
        if (pedido.previaEsperada == null)
            throw PreviaDivergenteException("A confirmação veio sem a prévia; abra a devolução de novo.")
        val id = "devolucao-entrega:$nota:${pedido.chave}"
        store.reservarChave(id, contrato, assinatura(pedido), usuario,
            "Esta confirmação já foi usada com outras quantidades; abra a devolução de novo")
        return VinculoAdiantamentoController.resposta(operacoes.iniciarComResultado(id, TIPO, contrato, usuario.name ?: usuario.userName) {
            service.executar(contrato, nota, pedido, id, usuario)
        })
    }

    @GetMapping("/{contrato}/entregas/{nota}/devolucao/pendente")
    fun pendente(@PathVariable contrato: Int, @PathVariable nota: Int, auth: Authentication): ResponseEntity<DevolucaoAConcluir> =
        service.pendente(contrato, nota, exigirPapel(auth))?.let { ResponseEntity.ok(DevolucaoAConcluir(it.docEntry, it.docNum)) }
            ?: ResponseEntity.noContent().build()

    @PostMapping("/{contrato}/entregas/{nota}/devolucao/concluir")
    fun concluir(@PathVariable contrato: Int, @PathVariable nota: Int, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        val usuario = exigirPapel(auth)
        val operacao = checkNotNull(service.pendente(contrato, nota, usuario)?.operacao) { "Esta nota não tem devolução do portal pendente; atualize a tela." }
        // o SAP diz que falta um passo: um registro CONCLUIDO nao vale
        return VinculoAdiantamentoController.resposta(operacoes.iniciarComResultado(operacao, TIPO, contrato, usuario.name ?: usuario.userName, { false }) {
            service.concluir(contrato, nota, operacao, usuario)
        })
    }

    @GetMapping("/{contrato}/entregas/operacoes/{operacao}")
    fun operacao(@PathVariable contrato: Int, @PathVariable operacao: String, auth: Authentication): OperacaoVendaFutura {
        exigirPapel(auth)
        return operacoes.doContrato(operacao, contrato, TIPO)
    }

    private fun exigirPapel(auth: Authentication): User {
        if (!DevolucaoEntregaVendaFuturaService.podeEmitir(auth))
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        return auth as User
    }

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("message" to e.message))

    @ExceptionHandler(ConsultaEmAndamentoException::class)
    fun emAndamento(e: ConsultaEmAndamentoException) = ConsultaEmAndamentoHandler.resposta(e)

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

/** Devolucao gravada no SAP a espera dos passos finais. */
class DevolucaoAConcluir(val docEntry: Int, val docNum: String?)
