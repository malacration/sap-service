package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.comercial.LeiturasContratoNoPrazo
import br.andrew.sap.services.comercial.correcao.ConsultaEmAndamentoException
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.self.vendafutura.PedidoTroca
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.comercial.troca.ResultadoTroca
import br.andrew.sap.services.comercial.troca.PreviaDivergenteException
import br.andrew.sap.services.comercial.troca.ResultadoTrocaIncertoException
import br.andrew.sap.services.comercial.troca.PreviaTroca
import br.andrew.sap.services.comercial.troca.TrocaContratoService
import br.andrew.sap.services.security.liberacao.LiberacaoIndisponivelException
import br.andrew.sap.services.security.liberacao.LiberacaoNecessariaException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Troca de produtos do contrato de venda futura.
 *
 *  - POST troca/previa  roda a troca inteira sem gravar: frete atual e novo com a base de cada parte,
 *    diferencas, boletos a devolver e a emitir, liberacoes exigidas, erros e avisos;
 *  - POST troca         mesma regra, grava. Recusa (409) se a previa tiver erro ou faltar liberacao,
 *    e (409, codigo PREVIA_DIVERGENTE, com a previa nova) se o recalculo dentro da trava nao bater
 *    com a previaEsperada que o vendedor confirmou. Os avisos da resposta dizem o que ainda falta fazer.
 */
@RestController
@RequestMapping("contrato-venda-futura")
class TrocaContratoController(val trocaService: TrocaContratoService, val contratos: ContratoVendaFuturaService,
    private val leituras: LeiturasContratoNoPrazo) {

    @PostMapping("troca/previa")
    fun previa(@RequestBody pedido: PedidoTroca, auth: Authentication): PreviaTroca {
        val id = pedido.docEntry.trim().toIntOrNull() ?: throw IllegalArgumentException("Contrato inválido: ${pedido.docEntry}")
        val solicitante = LiberacaoContratoController.solicitante(auth)
        return leituras.contrato("previa-troca", id, listOf((auth as? User)?.let(LeiturasContratoNoPrazo::recorte) ?: auth.name, pedido),
            autorizar = { AcessoContratoVendaFutura.exigirMovimentacao(contratos.getById(pedido.docEntry).tryGetValue<Contrato>(), auth) }) {
            trocaService.previa(pedido, solicitante)
        }
    }

    @PostMapping("troca")
    fun troca(@RequestBody pedido: PedidoTroca, auth: Authentication): ResultadoTroca {
        AcessoContratoVendaFutura.exigirMovimentacao(contratos.getById(pedido.docEntry).tryGetValue<Contrato>(), auth)
        return try {
            ResultadoTroca.de(trocaService.executar(pedido, LiberacaoContratoController.solicitante(auth)))
        } catch (e: Exception) {
            if (e is ResultadoTrocaIncertoException) throw e
            if (br.andrew.sap.services.security.liberacao.LiberacaoContratoService.resultadoIncerto(e))
                throw ResultadoTrocaIncertoException(e)
            throw e
        }
    }

    @ExceptionHandler(ResultadoTrocaIncertoException::class)
    fun resultadoIncerto(e: ResultadoTrocaIncertoException) = ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
        .body(mapOf("codigo" to "RESULTADO_INCERTO", "mensagem" to "Não foi possível confirmar o resultado da troca; confira o contrato antes de tentar novamente."))

    /** O changeset da troca e um so: a recusa do SAP desfez tudo, e a tela pode manter o formulario e mostrar o motivo. */
    @ExceptionHandler(BatchRecusadoException::class)
    fun recusada(e: BatchRecusadoException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("codigo" to "NADA_GRAVADO", "mensagem" to e.message))

    /** A troca nem chegou a sair: mesmo codigo da recusa, com 503. */
    @ExceptionHandler(SapIndisponivelException::class)
    fun indisponivel(e: SapIndisponivelException) = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(mapOf("codigo" to e.codigo, "mensagem" to e.message))

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("mensagem" to e.message))

    @ExceptionHandler(ConsultaEmAndamentoException::class)
    fun emAndamento(e: ConsultaEmAndamentoException) = ConsultaEmAndamentoHandler.resposta(e)

    @ExceptionHandler(IllegalStateException::class)
    fun conflito(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("mensagem" to e.message))

    @ExceptionHandler(LiberacaoNecessariaException::class)
    fun necessaria(e: LiberacaoNecessariaException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("mensagem" to e.message, "liberacoesNecessarias" to e.regras.map { it.name }))

    @ExceptionHandler(PreviaDivergenteException::class)
    fun divergente(e: PreviaDivergenteException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("mensagem" to e.message, "codigo" to "PREVIA_DIVERGENTE", "previa" to e.previa))

    @ExceptionHandler(LiberacaoIndisponivelException::class)
    fun indisponivel(e: LiberacaoIndisponivelException) =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(mapOf("mensagem" to e.message))
}

