package br.andrew.sap.controllers.authentication

import br.andrew.sap.controllers.handler.ErroDto
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.security.TravaOtpService
import br.andrew.sap.services.security.TravaRegraService
import br.andrew.sap.model.trava.TravaRegra
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import br.andrew.sap.services.security.liberacao.RegraLiberacaoContrato
import br.andrew.sap.services.security.liberacao.PessoaNaoConfirmadaException
import br.andrew.sap.services.security.liberacao.Solicitante
import org.springframework.format.annotation.DateTimeFormat
import java.time.LocalDate
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/**
 * Gera o codigo de liberacao (OTP) das travas da TransactionNotification.
 *
 * Restricao de quem pode gerar:
 *  - producao (spring.security.disable=false): o rules.yml libera GET /trava/otp para os papeis de
 *    liberacao (admin ja cobre tudo pelo curinga) e o codigo confere o papel DA REGRA (PapelDaRegra).
 *  - homologacao (spring.security.disable=true): a cadeia vira permitAll e o filtro de
 *    papel nao roda; o endpoint fica aberto para teste. O check em codigo abaixo so
 *    atua quando `auth` e um User autenticado de verdade.
 *
 * O segredo nao trafega para o front: o front so recebe o codigo ja calculado.
 */
@RestController
@RequestMapping("trava")
class TravaOtpController(
    val travaOtpService: TravaOtpService,
    val travaRegraService: TravaRegraService,
    val telegramService: TelegramRequestService,
    val liberacaoContratoService: LiberacaoContratoService,
) {
    private val log = LoggerFactory.getLogger(TravaOtpController::class.java)

    /** Papeis proprios de travas da TN aceitos em U_Papel (ver PapelDaRegra). */
    @field:org.springframework.beans.factory.annotation.Value("\${trava.papeis-extras:}")
    var papeisExtras: String = ""

    /**
     * @param contrato obrigatorio nas regras de contrato de venda futura (RegraLiberacaoContrato): o
     *   codigo so vale para ele. Ignorado nas travas da TransactionNotification.
     * @param limite teto (%) do desconto liberado, so na DESCONTO_CONTRATO. Obrigatorio nela.
     * @param frete frete por unidade aprovado, so na FRETE_TROCA. Obrigatorio nela.
     * @param vencimento novo vencimento do boleto da troca, so na INADIMPLENCIA_CONTRATO. Opcional.
     */
    @GetMapping("/otp")
    fun gerar(
        @RequestParam("regra") regra: String,
        @RequestParam("contrato", required = false) contrato: Int?,
        @RequestParam("limite", required = false) limite: Double?,
        @RequestParam("frete", required = false) frete: java.math.BigDecimal?,
        @RequestParam("vencimento", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) vencimento: LocalDate?,
        auth: Authentication,
    ): TravaOtpResponse {
        val user = auth as? User
        val regraNorm = regra.trim().uppercase()

        // Desativar/apagar no catalogo tem que valer aqui tambem: sem isso, quem tem o papel
        // ainda geraria codigo valido passando a regra direto na URL (o catalogo so escondia
        // a opcao do select). So emite se a regra existir e estiver ATIVA em TRAVA_REGRA.
        val regraAtiva = travaRegraService.ativa(regraNorm)
            ?: throw IllegalArgumentException("Regra '$regraNorm' inexistente ou inativa. Cadastre ou ative em Configuracoes > Regras de Trava.")

        if (user != null && !PapelDaRegra.podeGerar(user, regraAtiva, PapelDaRegra.extras(papeisExtras)))
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Sem permissao para gerar codigo de liberacao desta regra")

        val quem = user?.let { "${it._name} (${it.id})" } ?: "desconhecido"
        val regraContrato = RegraLiberacaoContrato.from(regraNorm)
        val janela = travaOtpService.janelaAtual()
        val codigo = if (regraContrato != null) {
            val doc = contrato ?: throw IllegalArgumentException("Informe o contrato: o codigo da regra $regraNorm so vale para um contrato")
            // Sem o registro de quem gerou, a troca do codigo e recusada: grava antes de devolver.
            liberacaoContratoService.registrarEmissao(regraContrato, doc, janela,
                user?.let(Solicitante::de) ?: Solicitante("desconhecido", "desconhecido"), limite, vencimento, frete)
            travaOtpService.gerar(regraNorm, janela, doc.toString())
        } else {
            travaOtpService.gerar(regraNorm, janela)
        }

        val alvo = if (regraContrato != null) " no contrato $contrato" else ""
        // Auditoria: registra QUEM e QUAL regra, nunca o codigo em si.
        log.info("Codigo de liberacao de trava gerado por {} para regra {}{}", quem, regraNorm, alvo)
        runCatching {
            telegramService.send("Liberacao de trava: $quem gerou codigo para a regra '$regraNorm'$alvo")
        }

        return TravaOtpResponse(
            regra = regraNorm,
            codigo = codigo,
            expiraEmSegundos = travaOtpService.segundosParaProximaJanela(),
            contrato = if (regraContrato != null) contrato else null,
        )
    }

    /** Pedido invalido ou sem permissao: resposta com o motivo, e nao o 500 com alerta no Telegram do handler global. */
    @ExceptionHandler(IllegalArgumentException::class)
    fun invalido(e: IllegalArgumentException): ResponseEntity<ErroDto> = ResponseEntity.badRequest().body(ErroDto(e.message ?: "Pedido inválido", ""))

    @ExceptionHandler(PessoaNaoConfirmadaException::class)
    fun semPessoa(e: PessoaNaoConfirmadaException): ResponseEntity<ErroDto> = ResponseEntity.status(HttpStatus.CONFLICT).body(ErroDto(e.message ?: "", ""))

    @ExceptionHandler(ResponseStatusException::class)
    fun recusado(e: ResponseStatusException): ResponseEntity<ErroDto> = ResponseEntity.status(e.statusCode).body(ErroDto(e.reason ?: e.message, ""))

    /** Regras ativas que o usuario logado pode gerar - popula o select da tela de Liberacao de Trava. */
    @GetMapping("/regras/permitidas")
    fun permitidas(auth: Authentication): List<RegraPermitidaDto> {
        val user = auth as? User
        return travaRegraService.listar(false)
            .filter { user == null || PapelDaRegra.podeGerar(user, it, PapelDaRegra.extras(papeisExtras)) }
            .map {
                RegraPermitidaDto(
                    codigo = it.Code ?: "",
                    descricao = it.U_Descricao,
                    vinculaContrato = RegraLiberacaoContrato.from(it.Code) != null,
                    aceitaLimite = RegraLiberacaoContrato.from(it.Code) == RegraLiberacaoContrato.DESCONTO_CONTRATO,
                    aceitaVencimento = RegraLiberacaoContrato.from(it.Code) == RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO,
                    aceitaFrete = RegraLiberacaoContrato.from(it.Code) == RegraLiberacaoContrato.FRETE_TROCA,
                )
            }
    }

    companion object {
        const val ROLE = PapelDaRegra.ROLE_GENERICO
    }
}

/**
 * Quem pode gerar o codigo de cada regra.
 *  - regra com U_Papel no catalogo: esse papel;
 *  - regra sem U_Papel: `liberacao_trava` (travas da TN, comportamento antigo);
 *  - regra de contrato de venda futura: U_Papel ou o papel padrao dela, nunca `liberacao_trava`.
 * Admin gera tudo. U_Papel fora dos permitidos (ex.: `vendedor`, que daria o codigo a todo vendedor)
 * nao vale: a regra passa a ser gerada so por admin. Papel proprio de trava da TN (ex.: `logistica`)
 * entra pela propriedade `trava.papeis-extras` (lista separada por virgula).
 */
object PapelDaRegra {
    const val ROLE_GENERICO = "liberacao_trava"
    const val ADMIN = "admin"

    /** Papeis aceitos em TRAVA_REGRA.U_Papel: os de liberacao conhecidos, admin e os extras configurados. */
    fun permitidos(extras: Set<String> = emptySet()): Set<String> =
        RegraLiberacaoContrato.papeis + ROLE_GENERICO + ADMIN + extras

    fun extras(config: String?): Set<String> =
        config.orEmpty().split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    fun validar(papel: String?, extras: Set<String> = emptySet()) {
        val p = papel?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        val permitidos = permitidos(extras)
        if (p !in permitidos)
            throw ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Papel '$p' nao pode liberar regras. Use um destes: ${permitidos.sorted().joinToString()}")
    }

    fun exigido(regra: TravaRegra, extras: Set<String> = emptySet()): String {
        val papel = regra.U_Papel?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (papel != null && papel !in permitidos(extras)) return ADMIN
        val contrato = RegraLiberacaoContrato.from(regra.Code)
        if (contrato != null)
            return if (papel == null || papel == ROLE_GENERICO) contrato.papelPadrao else papel
        return papel ?: ROLE_GENERICO
    }

    fun podeGerar(user: User, regra: TravaRegra, extras: Set<String> = emptySet()): Boolean =
        user.isAdmin() || user.roles.contains(exigido(regra, extras))
}

data class TravaOtpResponse(
    val regra: String,
    val codigo: String,
    val expiraEmSegundos: Long,
    val contrato: Int? = null,
)

data class RegraPermitidaDto(
    val codigo: String,
    val descricao: String?,
    val vinculaContrato: Boolean,
    val aceitaLimite: Boolean,
    val aceitaVencimento: Boolean,
    val aceitaFrete: Boolean = false,
)
