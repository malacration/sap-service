package br.andrew.sap.controllers.comercial

import br.andrew.sap.infrastructure.sha256Hex
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.correcao.ContratoExcluidoPrevia
import br.andrew.sap.services.comercial.correcao.CorrecaoPendenciaService
import br.andrew.sap.services.comercial.correcao.DecisaoContratoNoPrazo
import br.andrew.sap.services.comercial.correcao.PreviaCorrecoes
import br.andrew.sap.services.comercial.operacao.ErroComCodigo
import br.andrew.sap.services.comercial.operacao.ExecutorOperacoesVendaFutura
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
import org.springframework.web.server.ResponseStatusException

/**
 * Correcao das pendencias da lista fixa (so admin: nenhum papel do rules.yml libera a rota, e o codigo confere de novo):
 *  - GET  previa            todas as correcoes: situacao no SAP, lancamentos planejados e divergencias;
 *  - POST {id}/aplicar      enfileira uma correcao (202 + operacao; 200 se ja aplicada). O corpo e vazio: valores e documentos
 *                           vem da lista do servidor;
 *  - GET  {id}/operacao     estado da operacao;
 *  - GET  contratos-excluidos                  contratos fora das rotinas a espera de uma decisao (409 EM_ANDAMENTO se demorar);
 *  - POST contratos-excluidos/{contrato}/liberar   enfileira o registro da decisao (corpo {"motivo", "resolvidasAMao"}), que devolve o
 *                           contrato as rotinas (202 + operacao; pedido invalido = 400). Repetir o mesmo pedido e seguro;
 *  - GET  contratos-excluidos/{contrato}/operacoes/{operacao}   estado do registro; terminado, consulte os contratos de novo.
 */
@RestController
@RequestMapping("correcao-pendencias")
class CorrecaoPendenciaController(
    private val service: CorrecaoPendenciaService,
    private val operacoes: ExecutorOperacoesVendaFutura,
    private val decisoes: DecisaoContratoNoPrazo,
) {
    @GetMapping("previa")
    fun previa(auth: Authentication): PreviaCorrecoes {
        admin(auth)
        return service.previa()
    }

    @PostMapping("{id}/aplicar")
    fun aplicar(@PathVariable id: String, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        val usuario = admin(auth)
        return VinculoAdiantamentoController.resposta(operacoes.iniciarComResultado(operacao(id), TIPO, service.contrato(id),
            usuario.name ?: usuario.userName, { service.concluida(id) }) {
            // antes de a operacao aparecer terminada: e ai que a tela consulta os contratos de novo
            try { service.aplicar(id, usuario) } finally { decisoes.descartarAtrasada() }
        })
    }

    @GetMapping("{id}/operacao")
    fun operacao(@PathVariable id: String, auth: Authentication): OperacaoVendaFutura {
        admin(auth)
        return operacoes.consultar(operacao(id))?.takeIf { it.tipo == TIPO }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Operação não encontrada")
    }

    @GetMapping("contratos-excluidos")
    fun contratosExcluidos(auth: Authentication): List<ContratoExcluidoPrevia> {
        admin(auth)
        return decisoes.listar()
    }

    @PostMapping("contratos-excluidos/{contrato}/liberar")
    fun liberar(@PathVariable contrato: Int, @RequestBody pedido: PedidoLiberacaoContrato, auth: Authentication): ResponseEntity<OperacaoVendaFutura> {
        val usuario = admin(auth)
        val resolvidas = pedido.resolvidasAMao.orEmpty().distinct().sorted()
        val motivo = decisoes.validar(contrato, pedido.motivo, resolvidas)
        // o conteudo entra no id: outro pedido no mesmo contrato nao pode receber o resultado deste
        val id = "$DECISAO:$contrato:" + sha256Hex("$motivo\n${resolvidas.joinToString("\n")}").take(16)
        // concluida roda de novo: a gravacao nao duplica, e uma correcao pode ter ficado divergente depois
        return VinculoAdiantamentoController.resposta(operacoes.iniciarComResultado(id, DECISAO, contrato,
            usuario.name ?: usuario.userName, { false }) {
            decisoes.registrar(contrato, motivo, usuario, resolvidas)
            ResultadoOperacao(emptyList())
        })
    }

    @GetMapping("contratos-excluidos/{contrato}/operacoes/{operacao}")
    fun operacaoDecisao(@PathVariable contrato: Int, @PathVariable operacao: String, auth: Authentication): OperacaoVendaFutura {
        admin(auth)
        return operacoes.doContrato(operacao, contrato, DECISAO)
    }

    private fun admin(auth: Authentication): User {
        if (auth !is User || !auth.isAdmin())
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Você não tem permissão para acessar este recurso.")
        return auth
    }

    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("message" to e.message))

    @ExceptionHandler(IllegalStateException::class)
    fun conflito(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT)
        .body(mapOf("message" to e.message, "codigo" to (e as? ErroComCodigo)?.codigo).filterValues { it != null })

    companion object {
        const val TIPO = "CORRECAO_PENDENCIA"
        const val DECISAO = "DECISAO_CONTRATO"
        fun operacao(id: String) = "correcao-pendencia:$id"
    }
}

/** [resolvidasAMao] = correcoes divergentes que o admin conferiu e aceita como feitas a mao no SAP. */
data class PedidoLiberacaoContrato(val motivo: String? = null, val resolvidasAMao: List<String>? = null)
