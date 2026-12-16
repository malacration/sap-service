package br.andrew.sap.controllers.authentication

import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.security.TravaOtpService
import br.andrew.sap.services.security.TravaRegraService
import br.andrew.sap.model.trava.TravaRegra
import br.andrew.sap.services.security.liberacao.LiberacaoContratoService
import br.andrew.sap.services.security.liberacao.RegraLiberacaoContrato
import br.andrew.sap.services.security.liberacao.Solicitante
import org.springframework.format.annotation.DateTimeFormat
import java.time.LocalDate
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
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
            ?: throw Exception("Regra '$regraNorm' inexistente ou inativa. Cadastre ou ative em Configuracoes > Regras de Trava.")

        if (user != null && !PapelDaRegra.podeGerar(user, regraAtiva))
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Sem permissao para gerar codigo de liberacao desta regra")

        val quem = user?.let { "${it._name} (${it.id})" } ?: "desconhecido"
        val regraContrato = RegraLiberacaoContrato.from(regraNorm)
        val janela = travaOtpService.janelaAtual()
        val codigo = if (regraContrato != null) {
            val doc = contrato ?: throw IllegalArgumentException("Informe o contrato: o codigo da regra $regraNorm so vale para um contrato")
            // Sem o registro de quem gerou, a troca do codigo e recusada: grava antes de devolver.
            liberacaoContratoService.registrarEmissao(regraContrato, doc, janela,
                Solicitante(user?.id ?: "desconhecido", user?._name ?: "desconhecido"), limite, vencimento, frete)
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

    /** Regras ativas que o usuario logado pode gerar - popula o select da tela de Liberacao de Trava. */
    @GetMapping("/regras/permitidas")
    fun permitidas(auth: Authentication): List<RegraPermitidaDto> {
        val user = auth as? User
        return travaRegraService.listar(false)
            .filter { user == null || PapelDaRegra.podeGerar(user, it) }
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
 * Admin gera tudo.
 */
object PapelDaRegra {
    const val ROLE_GENERICO = "liberacao_trava"

    fun exigido(regra: TravaRegra): String {
        val papel = regra.U_Papel?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val contrato = RegraLiberacaoContrato.from(regra.Code)
        if (contrato != null)
            return if (papel == null || papel == ROLE_GENERICO) contrato.papelPadrao else papel
        return papel ?: ROLE_GENERICO
    }

    fun podeGerar(user: User, regra: TravaRegra): Boolean =
        user.isAdmin() || user.roles.contains(exigido(regra))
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
