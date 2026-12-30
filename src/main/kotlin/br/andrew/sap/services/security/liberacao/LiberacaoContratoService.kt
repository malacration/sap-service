package br.andrew.sap.services.security.liberacao

import br.andrew.sap.infrastructure.sha256Hex
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.cadastro.EmployeesInfoService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.security.TravaOtpService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID

/** Nao se sabe que pessoa esta por tras do login: sem isso nao da para garantir que ela nao usa o proprio codigo. */
class PessoaNaoConfirmadaException(causa: Throwable? = null) :
    IllegalStateException("Não foi possível confirmar o seu cadastro no SAP, e a liberação depende dele. Tente novamente em instantes.", causa)

/**
 * Quem pede ou usa a liberacao. `chave` (origem + id) e o que amarra o nonce: colaborador (EmployeeID)
 * e vendedor (SalesPersonCode) dividem o mesmo espaco numerico de id. `nome` so vai para log e aviso.
 * `empId` e `slpCode` dizem quem e a pessoa: ela pode entrar com uma chave ou com a outra. `vinculoFalhou` =
 * o login nao conseguiu saber se ha um vendedor por tras do colaborador ([User.vinculoVendedorFalhou]).
 */
data class Solicitante(val id: String, val nome: String, val origem: String? = null, val login: String? = null,
                       val empId: Int? = null, val slpCode: Int? = null, val vinculoFalhou: Boolean = false) {
    val chave: String get() = origem?.let { "$it:$id" } ?: id

    companion object {
        fun de(user: User): Solicitante {
            val login = IdentidadePortal.doLogin(user)
            return Solicitante(user.id, user._name, user.origin.name, user.userName, login.empId, login.slpCode, user.vinculoVendedorFalhou)
        }
    }
}

data class LiberacaoEmitida(
    val nonce: String,
    val regra: String,
    val contrato: Int,
    val expiraEm: String,
    val limite: Double? = null,
    val vencimento: String? = null,
    val frete: java.math.BigDecimal? = null,
)

/** Liberacoes reservadas para uma gravacao. So existe entre reservar() e consumir()/liberar(). */
class ReservaLiberacao internal constructor(
    val token: String,
    val contrato: Int,
    internal val porHash: Map<String, Liberacao>,
) {
    val liberacoes: Map<RegraLiberacaoContrato, Liberacao> =
        porHash.values.associateBy { it.regraEnum() }

    fun de(regra: RegraLiberacaoContrato): Liberacao? = liberacoes[regra]
}

/**
 * Liberacao por OTP + nonce das acoes de um contrato de venda futura (frete digitado, inadimplencia,
 * desconto acima do limite).
 *
 * Fluxo:
 *  1. o liberador gera o codigo em GET /trava/otp?regra=X&contrato=N (o papel exigido e o da regra) e
 *     o backend grava quem gerou (registrarEmissao);
 *  2. quem faz a troca digita o codigo; trocarCodigo valida (janela atual ou anterior, amarrado ao
 *     contrato), impede reuso do codigo e devolve um nonce aleatorio de 256 bits;
 *  3. a previa da troca so confere o nonce (exigir); a gravacao reserva (reservar), grava no SAP e
 *     so entao consome (consumir). Se a gravacao falhar a reserva e desfeita (liberar).
 *
 * O nonce fica preso a contrato + usuario + regra + operacao, expira em `ttl` e so existe um ativo
 * por combinacao. Codigo e nonce nunca vao para log nem Telegram.
 */
@Service
class LiberacaoContratoService(
    private val store: LiberacaoStore,
    private val otpService: TravaOtpService,
    private val telegram: TelegramRequestService,
    @Value("\${venda-futura.liberacao.ttl-minutos:30}") private val ttlMinutos: Long,
    @Value("\${venda-futura.liberacao.reserva-minutos:5}") private val reservaMinutos: Long,
    @Value("\${venda-futura.liberacao.max-falhas:5}") private val maxFalhas: Long,
    @Value("\${venda-futura.liberacao.bloqueio-minutos:10}") private val bloqueioMinutos: Long,
    @Value("\${venda-futura.liberacao.intervalo-solicitacao-segundos:60}") private val intervaloSolicitacao: Long,
    /** "Hoje" do negocio (Rovema, RO): depois das 20h em Porto Velho o UTC ja e amanha. */
    @Value("\${venda-futura.zona-negocio:$ZONA_PADRAO}") zonaNegocio: String = ZONA_PADRAO,
) {
    val zonaNegocio: java.time.ZoneId = java.time.ZoneId.of(zonaNegocio)
    private val log = LoggerFactory.getLogger(LiberacaoContratoService::class.java)
    private val random = SecureRandom()
    internal var clock: Clock = Clock.systemUTC()

    val ttl: Duration get() = Duration.ofMinutes(ttlMinutos)

    /** Historico do contrato (rastreio). Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var historico: HistoricoContratoService? = null

    /** Colaborador por tras do login interno de vendedor. Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var colaboradores: EmployeesInfoService? = null

    private fun exigirVinculoConhecido(solicitante: Solicitante) {
        if (solicitante.vinculoFalhou) throw PessoaNaoConfirmadaException()
    }

    /** Nao usa o IdentidadePortalService: la a consulta que falha vira "sem colaborador", e aqui ela tem que recusar. */
    private fun colaborador(solicitante: Solicitante): Int? = solicitante.empId ?: solicitante.slpCode?.let { vendedor ->
        try {
            colaboradores?.getEmployeeIdBySalesPersonCode(vendedor)
        } catch (e: Exception) {
            log.warn("Liberacao: colaborador do vendedor {} nao lido no SAP: {}", vendedor, e.message)
            throw PessoaNaoConfirmadaException(e)
        }
    }

    /** Chamado pelo GET /trava/otp. Sem esse registro o codigo nao pode ser trocado (falha fechada). */
    fun registrarEmissao(regra: RegraLiberacaoContrato, contrato: Int, janela: Long, liberador: Solicitante,
                         limite: Double? = null, vencimento: LocalDate? = null, frete: java.math.BigDecimal? = null) {
        if (regra == RegraLiberacaoContrato.DESCONTO_CONTRATO && limite == null)
            throw IllegalArgumentException("Informe o teto de desconto liberado (%)")
        if (regra == RegraLiberacaoContrato.FRETE_TROCA && frete == null)
            throw IllegalArgumentException("Informe o frete por unidade aprovado")
        if (frete != null && regra != RegraLiberacaoContrato.FRETE_TROCA)
            throw IllegalArgumentException("Frete aprovado só se aplica à regra ${RegraLiberacaoContrato.FRETE_TROCA}")
        if (frete != null && frete.signum() < 0)
            throw IllegalArgumentException("O frete aprovado não pode ser negativo")
        if (limite != null && (limite < 0.0 || limite > 100.0))
            throw IllegalArgumentException("O teto de desconto deve estar entre 0 e 100%")
        if (limite != null && regra != RegraLiberacaoContrato.DESCONTO_CONTRATO)
            throw IllegalArgumentException("Teto de desconto só se aplica à regra ${RegraLiberacaoContrato.DESCONTO_CONTRATO}")
        if (vencimento != null && regra != RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO)
            throw IllegalArgumentException("Novo vencimento só se aplica à regra ${RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO}")
        if (vencimento != null && vencimento.isBefore(LocalDate.now(clock.withZone(zonaNegocio))))
            throw IllegalArgumentException("O novo vencimento não pode estar no passado")
        exigirVinculoConhecido(liberador)
        val emissao = EmissaoOtp(liberador.id, nomeSeguro(liberador.nome, liberador.login, liberador.chave)
            ?: nomeNeutro(liberador.chave), Instant.now(clock).toString(), limite, vencimento?.toString(),
            frete?.setScale(4, java.math.RoundingMode.HALF_UP), liberador.chave, liberador.login,
            colaborador(liberador), liberador.slpCode)
        // duas janelas: o codigo vale na janela em que nasceu e na seguinte
        store.registrarEmissao(regra.name, contrato, janela, emissao, Duration.ofSeconds(otpService.janelaSegundos * 2 + 30))
    }

    fun trocarCodigo(contrato: Int, regraCodigo: String, codigo: String?, solicitante: Solicitante): LiberacaoEmitida {
        val regra = RegraLiberacaoContrato.exigir(regraCodigo)
        exigirVinculoConhecido(solicitante)
        // antes de contar: se o SAP nao responder, a pessoa nao perde tentativa
        val empId = colaborador(solicitante)
        // conta ANTES de validar (INCR atomico): rajada em paralelo nao ganha mais tentativas. Por
        // usuario, para um vendedor nao bloquear o contrato dos outros; e um teto maior por contrato.
        val bloqueio = Duration.ofMinutes(bloqueioMinutos)
        val muitas = "Muitas tentativas de código inválido para este contrato. Aguarde $bloqueioMinutos minutos e peça um novo código."
        val doUsuario = store.registrarFalha(contrato, regra.name, solicitante.chave, bloqueio)
        if (doUsuario > maxFalhas) throw IllegalStateException(muitas)
        // o teto do contrato so conta tentativa de quem ainda esta dentro do proprio teto: um usuario
        // martelando depois de bloqueado nao enche o contador do contrato e nao tranca os outros
        val doContrato = store.registrarFalha(contrato, regra.name, null, bloqueio)
        if (doContrato > maxFalhas * FATOR_TENTATIVAS_CONTRATO) throw IllegalStateException(muitas)

        val epoch = Instant.now(clock).epochSecond
        val janela = otpService.janelaDoCodigo(regra.name, codigo, contrato.toString(), epoch)
        if (janela == null) {
            log.warn("Codigo de liberacao invalido: contrato {} regra {} usuario {}", contrato, regra, solicitante.id)
            throw IllegalArgumentException("Código de liberação inválido ou expirado para este contrato.")
        }
        val emissao = store.emissao(regra.name, contrato, janela)
            ?: throw IllegalArgumentException("Código de liberação não reconhecido. Peça ao liberador um novo código.")
        // separacao de funcoes: quem gerou o codigo nao usa o proprio codigo (nem admin), mesmo entrando por outro login
        if ((emissao.geradoPorChave ?: emissao.geradoPorId) == solicitante.chave ||
            (emissao.geradoPorChave == null && emissao.geradoPorId == solicitante.id) ||
            (emissao.geradoPorSlpCode != null && emissao.geradoPorSlpCode == solicitante.slpCode) ||
            (emissao.geradoPorEmpId != null && emissao.geradoPorEmpId == empId)) {
            log.warn("Tentativa de usar o proprio codigo de liberacao: contrato {} regra {} usuario {}", contrato, regra, solicitante.chave)
            avisar("Liberação ${regra.name} recusada no contrato $contrato: ${solicitante.nome} tentou usar um código gerado por ele mesmo")
            throw IllegalArgumentException("O código foi gerado por você: a liberação precisa ser feita por outra pessoa.")
        }

        val nonce = novoNonce()
        val agora = Instant.now(clock)
        val liberacao = Liberacao(
            contrato = contrato,
            usuario = solicitante.chave,
            regra = regra.name,
            operacao = OPERACAO_TROCA,
            emitidoEm = agora.toString(),
            expiraEm = agora.plus(ttl).toString(),
            geradoPorId = emissao.geradoPorId,
            geradoPorNome = nomeSeguro(emissao.geradoPorNome, emissao.geradoPorLogin, emissao.geradoPorChave)
                ?: nomeNeutro(emissao.geradoPorChave),
            limite = emissao.limite,
            vencimento = emissao.vencimento,
            frete = emissao.frete,
            usuarioNome = nomeSeguro(solicitante.nome, solicitante.login, solicitante.chave)
                ?: nomeNeutro(solicitante.chave),
            usuarioLogin = solicitante.login,
            geradoPorChave = emissao.geradoPorChave,
            geradoPorLogin = emissao.geradoPorLogin,
        )
        val emitido = store.emitir(hash(nonce), liberacao, ttl, janela,
            Duration.ofSeconds(otpService.janelaSegundos * 2 + 30))
        if (!emitido)
            throw IllegalStateException("Este código já foi usado. Peça ao liberador o próximo código.")
        runCatching { store.limparFalhas(contrato, regra.name, solicitante.chave) }

        log.info("Liberacao {} emitida: contrato {} usuario {} (codigo gerado por {})",
            regra, contrato, solicitante.chave, emissao.geradoPorId)
        avisar("Liberação ${regra.name} aceita no contrato $contrato: ${solicitante.nome} usou o código gerado por ${emissao.geradoPorNome}")
        return LiberacaoEmitida(nonce, regra.name, contrato, liberacao.expiraEm, liberacao.limite, liberacao.vencimento, liberacao.frete)
    }

    /**
     * Avisa quem libera que existe um pedido. So contrato, filial, regra, quem pediu e o detalhe que o
     * front monta (valor pretendido) - nenhum dado do cliente.
     */
    fun solicitar(contrato: Int, filial: Int?, regraCodigo: String, detalhe: String?, solicitante: Solicitante) {
        val regra = RegraLiberacaoContrato.exigir(regraCodigo)
        val nova = store.marcarSolicitacao(contrato, solicitante.chave, regra.name, Duration.ofSeconds(intervaloSolicitacao))
        if (!nova)
            throw IllegalStateException("Já existe uma solicitação recente desta liberação. Aguarde o liberador.")
        val texto = detalhe
            ?.replace(Regex("[\\r\\n<>]+"), " ")
            ?.trim()
            ?.take(200)
            ?.takeIf { it.isNotEmpty() }
        log.info("Solicitacao de liberacao {}: contrato {} usuario {}", regra, contrato, solicitante.chave)
        avisar(buildString {
            append("Solicitação de liberação ${regra.name} (${regra.descricao}): ${solicitante.nome} pede código para o contrato $contrato")
            filial?.let { append(", filial $it") }
            texto?.let { append(". Detalhe: $it") }
            append(". Gere em Aprovações > Liberação de Trava.")
        })
    }

    /**
     * Liberacoes validas entre os nonces enviados, sem exigir nenhuma. Nao reserva nem consome. Nonce de outra
     * regra, contrato ou usuario e ignorado.
     */
    fun disponiveis(contrato: Int, usuario: String, nonces: List<String>?): Map<RegraLiberacaoContrato, Liberacao> =
        validas(contrato, usuario, nonces).mapValues { it.value.second }

    fun reservar(contrato: Int, usuario: String, nonces: List<String>?,
                 regras: Set<RegraLiberacaoContrato>): ReservaLiberacao {
        val token = UUID.randomUUID().toString()
        if (regras.isEmpty()) return ReservaLiberacao(token, contrato, emptyMap())
        val resolvidas = resolver(contrato, usuario, nonces, regras)
        val porHash = resolvidas.values.associate { it.first to it.second }
        when (store.reservar(porHash.keys.toList(), token, Duration.ofMinutes(reservaMinutos))) {
            is ResultadoReserva.Ok -> Unit
            is ResultadoReserva.Inexistente ->
                throw IllegalStateException("A liberação expirou ou já foi usada. Peça um novo código.")
            is ResultadoReserva.JaReservado ->
                throw IllegalStateException("Esta liberação já está sendo usada em outra gravação deste contrato. Aguarde e tente novamente.")
        }
        return ReservaLiberacao(token, contrato, porHash)
    }

    /**
     * Uso unico: apaga os nonces depois da gravacao no SAP. `detalhes` e o valor liberado por regra
     * (frete digitado, desconto, vencimento) - vai para log e aviso, para consulta posterior.
     */
    fun consumir(reserva: ReservaLiberacao, usuarioNome: String,
                 detalhes: Map<RegraLiberacaoContrato, String> = emptyMap()) {
        reserva.porHash.forEach { (hash, liberacao) ->
            try {
                store.consumir(hash, liberacao, reserva.token)
            } catch (e: Exception) {
                // A gravacao ja aconteceu; o nonce ainda expira pelo TTL. Nao desfaz a troca por isso.
                log.error("Nao foi possivel consumir a liberacao {} do contrato {}", liberacao.regra, reserva.contrato, e)
            }
            val detalhe = detalhes[liberacao.regraEnum()]
            log.info("Liberacao {} usada: contrato {} usuario {} gerado por {} detalhe {}",
                liberacao.regra, reserva.contrato, liberacao.usuario, liberacao.geradoPorId, detalhe ?: "-")
            avisar("Liberação ${liberacao.regra} usada no contrato ${reserva.contrato} por $usuarioNome " +
                "(código gerado por ${liberacao.geradoPorNome})" + (detalhe?.let { ": $it" } ?: ""))
            val regra = liberacao.regraEnum()
            val nomeSolicitante = nomeSeguro(liberacao.usuarioNome, liberacao.usuarioLogin, liberacao.usuario)
                ?: nomeNeutro(liberacao.usuario)
            val nomeLiberador = nomeSeguro(liberacao.geradoPorNome, liberacao.geradoPorLogin, liberacao.geradoPorId)
                ?: nomeNeutro(liberacao.geradoPorChave)
            // Code fixo pela reserva + regra (nada derivado do nonce vai para o SAP): uma linha por liberacao usada
            historico?.registrar(reserva.contrato,
                if (regra == RegraLiberacaoContrato.DESCONTO_CONTRATO) TipoEventoContrato.DESCONTO_LIBERADO else TipoEventoContrato.LIBERACAO_USADA,
                detalhe = br.andrew.sap.services.rastreio.HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS +
                    "Regra ${liberacao.regra} (${regra.descricao}); solicitada por $nomeSolicitante; liberada por $nomeLiberador" +
                    (liberacao.limite?.let { "; teto $it%" } ?: "") + (detalhe?.let { "; $it" } ?: ""),
                chave = "LIB-" + reserva.token.replace("-", "") + "-" + regra.ordinal)
        }
    }

    private fun nomeSeguro(nome: String?, login: String?, chave: String?): String? = nome?.trim()?.takeIf {
        !login.isNullOrBlank() && it.isNotEmpty() && !it.equals(login, ignoreCase = true) &&
            !it.equals(chave, ignoreCase = true) && !br.andrew.sap.model.authentication.IdentidadePortal.nomeIdentifica(it, login) &&
            br.andrew.sap.model.authentication.IdentidadePortal.emailValido(it) == null
    }

    private fun nomeNeutro(chave: String?): String {
        val partes = chave.orEmpty().split(":", limit = 2)
        val id = partes.getOrNull(1)?.toIntOrNull()
        val origem = partes.firstOrNull()
        val empId = id.takeIf { origem == "EmployeesInfo" }
        val slpCode = id.takeIf { origem == "SalePerson" }
        return br.andrew.sap.model.authentication.IdentidadePortal.nomeNeutro(empId, slpCode)
    }

    private fun nomeParaHistorico(solicitante: Solicitante): String =
        nomeSeguro(solicitante.nome, solicitante.login, solicitante.chave) ?: nomeNeutro(solicitante.chave)

    fun liberar(reserva: ReservaLiberacao) {
        reserva.porHash.keys.forEach { hash ->
            runCatching { store.liberar(hash, reserva.token) }
                .onFailure { log.warn("Nao foi possivel desfazer a reserva de liberacao do contrato {}", reserva.contrato, it) }
        }
    }

    /** Reserva, executa a gravacao e consome; desfaz a reserva se a gravacao lancar. */
    fun <T> executar(contrato: Int, solicitante: Solicitante, nonces: List<String>?,
                     regras: Set<RegraLiberacaoContrato>,
                     detalhes: (ReservaLiberacao) -> Map<RegraLiberacaoContrato, String> = { emptyMap() },
                     gravacao: (ReservaLiberacao) -> T): T {
        if (regras.isNotEmpty()) exigirVinculoConhecido(solicitante)
        val reserva = reservar(contrato, solicitante.chave, nonces, regras)
        val resultado = try {
            gravacao(reserva)
        } catch (e: Throwable) {
            // sem resposta do SAP (timeout) a gravacao pode ter acontecido: nao devolve o nonce. A
            // reserva expira junto com ele e o usuario pede um novo codigo se a troca nao entrou.
            if (resultadoIncerto(e))
                log.warn("Gravacao sem resposta no contrato {}: a liberacao fica reservada ate expirar", contrato)
            else
                liberar(reserva)
            throw e
        }
        consumir(reserva, solicitante.nome, detalhes(reserva))
        return resultado
    }

    fun cancelar(contrato: Int, regraCodigo: String, solicitante: Solicitante) {
        val regra = RegraLiberacaoContrato.exigir(regraCodigo)
        store.cancelar(contrato, solicitante.chave, regra.name)
        log.info("Liberacao {} cancelada: contrato {} usuario {}", regra, contrato, solicitante.chave)
        historico?.registrar(contrato, TipoEventoContrato.LIBERACAO_CANCELADA,
            detalhe = br.andrew.sap.services.rastreio.HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS +
                "Regra ${regra.name} (${regra.descricao}) descartada por ${nomeParaHistorico(solicitante)}")
    }

    private fun validas(contrato: Int, usuario: String, nonces: List<String>?): Map<RegraLiberacaoContrato, Pair<String, Liberacao>> =
        nonces.orEmpty()
            .filter { it.isNotBlank() }
            .distinct()
            .mapNotNull { nonce ->
                val h = hash(nonce.trim())
                store.buscar(h)?.let { h to it }
            }
            .filter { (_, l) ->
                l.contrato == contrato && l.usuario == usuario && l.operacao == OPERACAO_TROCA &&
                    RegraLiberacaoContrato.from(l.regra) != null &&
                    runCatching { Instant.parse(l.expiraEm).isAfter(Instant.now(clock)) }.getOrDefault(false)
            }
            .associateBy { it.second.regraEnum() }

    private fun resolver(contrato: Int, usuario: String, nonces: List<String>?,
                         regras: Set<RegraLiberacaoContrato>): Map<RegraLiberacaoContrato, Pair<String, Liberacao>> {
        if (regras.isEmpty()) return emptyMap()
        val validas = validas(contrato, usuario, nonces)
        val faltando = regras.filterNot { validas.containsKey(it) }
        if (faltando.isNotEmpty())
            throw LiberacaoNecessariaException(faltando.toSet())
        return validas.filterKeys { it in regras }
    }

    private fun novoNonce(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun avisar(mensagem: String) {
        runCatching { telegram.send(mensagem) }
    }

    companion object {
        const val OPERACAO_TROCA = "TROCA"
        /** Teto de tentativas por contrato + regra = maxFalhas x este fator (somando os usuarios). */
        const val FATOR_TENTATIVAS_CONTRATO = 4
        const val ZONA_PADRAO = "America/Porto_Velho"

        internal fun resultadoIncerto(e: Throwable): Boolean =
            generateSequence(e) { it.cause }.take(10).toList().let { causas ->
                causas.any { it is br.andrew.sap.services.comercial.troca.ResultadoTrocaIncertoException } ||
                    (!br.andrew.sap.services.abstracts.nadaEnviado(e) && causas.any {
                        it is org.springframework.web.client.ResourceAccessException || it is java.net.SocketTimeoutException
                    })
            }

        fun hash(nonce: String): String = sha256Hex(nonce)
    }
}

/** A acao precisa de liberacao que nao veio (ou expirou). A mensagem lista o que falta. */
class LiberacaoNecessariaException(val regras: Set<RegraLiberacaoContrato>) : RuntimeException(
    "Esta operação precisa de liberação: " + regras.joinToString("; ") { "${it.descricao} (${it.name})" } +
        ". Solicite o código e informe-o antes de confirmar."
)
