package br.andrew.sap.services.relatorio

import br.andrew.sap.model.relatorio.CatalogoRelatorio
import br.andrew.sap.model.relatorio.CatalogoResposta
import br.andrew.sap.model.relatorio.ColunaCalculada
import br.andrew.sap.model.relatorio.ColunaLayout
import br.andrew.sap.model.relatorio.LayoutVisao
import br.andrew.sap.model.relatorio.RelatorioVisao
import br.andrew.sap.model.relatorio.RelatorioVisaoPreferencia
import br.andrew.sap.model.relatorio.VisaoCompleta
import br.andrew.sap.model.relatorio.VisaoInfo
import br.andrew.sap.model.relatorio.VisaoResposta
import br.andrew.sap.model.relatorio.Visibilidade
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import java.math.BigInteger
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import tools.jackson.databind.ObjectMapper

class RelatorioVisaoException(val status: HttpStatus, val erro: String, override val message: String) : RuntimeException(message)

/** Quem esta chamando: `dono` = "origem:id" do login, `admin` = papel admin (mesmo mecanismo das regras de acesso). */
data class Ator(val dono: String, val nome: String?, val admin: Boolean)

/** Resultado de listar: `truncada` = ha mais visoes publicas do que o teto (o controller avisa no header X-Visoes-Truncada). */
data class ListaVisoes(val itens: List<VisaoInfo>, val truncada: Boolean)

/**
 * Visoes de um relatorio: varias por usuario, privadas (so o dono) ou publicas (todo mundo com acesso a tela).
 * Sem a flag `fields.relatorio-visao` os UDOs nao existem: a leitura devolve o padrao do sistema e a gravacao
 * e recusada com mensagem clara. A visao publica nunca libera a tela: as regras de acesso por URL continuam valendo.
 */
@Service
class RelatorioVisaoService(
    private val repositorio: RelatorioVisaoRepositorio,
    private val padroes: RelatorioVisaoPadraoRepositorio,
    catalogos: List<CatalogoRelatorio>,
    private val mapper: ObjectMapper,
    @Value("\${fields.relatorio-visao:false}") private val ativo: Boolean = false,
) {
    private val logger = LoggerFactory.getLogger(RelatorioVisaoService::class.java)
    private val catalogos = catalogos.associateBy { it.id }

    /**
     * Uma trava por dono: criar, renomear, editar e apagar as visoes de um dono nao se cruzam. Vale para UMA instancia
     * (producao roda 1 replica do sap-service); com varias, a checagem de versao continua, mas nao e atomica.
     */
    private val travas = ConcurrentHashMap<String, Any>()

    private fun <T> comTrava(dono: String, bloco: () -> T): T = synchronized(travas.computeIfAbsent(dono) { Any() }, bloco)

    // ---------------------------------------------------------------- leitura

    fun listar(relatorio: String, ator: Ator): ListaVisoes {
        catalogo(relatorio)
        if (!ativo) return ListaVisoes(listOf(), false)
        val proprias = repositorio.listarDoDono(relatorio, ator.dono)
        val publicas = repositorio.listarPublicas(relatorio, MAX_PUBLICAS)
        val visiveis = (proprias + publicas.itens.filter { it.U_Dono != ator.dono }).distinctBy { it.Code }
        val codigos = visiveis.map { it.Code }.toSet()
        val padrao = codigoPadrao(relatorio, ator, codigos)
        val itens = visiveis.map { info(it, relatorio, ator, it.Code == padrao, it.U_CopiaDe?.takeIf { c -> c in codigos }) }
            .sortedWith(compareByDescending<VisaoInfo> { it.minha }.thenBy { it.nome.lowercase(Locale.ROOT) }.thenBy { it.code })
        return ListaVisoes(itens, publicas.truncada)
    }

    fun obter(relatorio: String, code: String, ator: Ator): VisaoCompleta {
        val catalogo = catalogo(relatorio)
        val v = carregarLegivel(relatorio, code, ator)
        val padrao = resolverPadrao(relatorio, ator).view?.Code == v.Code
        return completa(catalogo, relatorio, v, ator, padrao)
    }

    /** O que vale para o usuario agora: a visao padrao dele (propria ou publica) ou, sem ela, o layout do catalogo. */
    fun minha(relatorio: String, ator: Ator): VisaoResposta {
        val catalogo = catalogo(relatorio)
        val r = resolverPadrao(relatorio, ator)
        val v = r.view ?: return resposta(catalogo, padrao(catalogo), false, null, r.aviso)
        val salvo = v.U_Config?.let { lerConfig(it) }
        return resposta(
            catalogo, salvo?.let { mesclar(catalogo, it) } ?: padrao(catalogo), salvo != null,
            info(v, relatorio, ator, true, copiaLegivel(v, ator)), r.aviso,
        )
    }

    // ---------------------------------------------------------------- escrita

    fun criar(relatorio: String, ator: Ator, nome: String, visibilidade: Visibilidade, layout: LayoutVisao): VisaoCompleta {
        val catalogo = catalogo(relatorio)
        exigirAtivo()
        val nomeOk = nomeValido(nome)
        val config = configValida(catalogo, layout)
        return comTrava(ator.dono) {
            val proprias = repositorio.listarDoDono(relatorio, ator.dono)
            exigirEspaco(proprias)
            exigirNomeLivre(proprias, relatorio, nomeOk, null)
            val nova = novaEntidade(relatorio, ator, nomeOk, visibilidade, config, null)
            gravarNova(nova)
            completa(catalogo, relatorio, nova, ator, false)
        }
    }

    /** Dono (qualquer campo) ou admin numa visao publica (nome e layout; a visibilidade e so do dono). `versao` = a que o front leu. */
    fun alterar(
        relatorio: String, code: String, ator: Ator,
        versao: Int?, nome: String?, visibilidade: Visibilidade?, layout: LayoutVisao?,
    ): VisaoCompleta {
        val catalogo = catalogo(relatorio)
        exigirAtivo()
        exigirCode(code)
        if (versao == null) invalido("Informe a versao da visao que voce leu (versao).")
        if (nome == null && visibilidade == null && layout == null) invalido("Informe nome, visibilidade ou layout para alterar.")
        val nomeOk = nome?.let { nomeValido(it) }
        val config = layout?.let { configValida(catalogo, it) }
        val inicial = carregarLegivel(relatorio, code, ator)
        return comTrava(inicial.U_Dono ?: "") {
            val v = buscarDaTela(relatorio, code) ?: throw naoExiste()
            exigirEdicao(v, ator)
            if (visibilidade != null && Visibilidade.doSap(v.U_Visib) != visibilidade && v.U_Dono != ator.dono) {
                throw semPermissao("So o dono da visao pode mudar a visibilidade.")
            }
            exigirVersao(v, versao)
            val campos = linkedMapOf<String, Any?>()
            if (nomeOk != null) {
                if (nomeOk.lowercase(Locale.ROOT) != nomeExibido(v, relatorio).lowercase(Locale.ROOT)) {
                    exigirNomeLivre(repositorio.listarDoDono(relatorio, v.U_Dono ?: ""), relatorio, nomeOk, v.Code)
                }
                campos["Name"] = nomeOk
            }
            if (visibilidade != null) campos["U_Visib"] = visibilidade.sap
            if (config != null) campos["U_Config"] = config
            atualizar(v, campos)
            completa(catalogo, relatorio, v, ator, resolverPadrao(relatorio, ator).view?.Code == v.Code)
        }
    }

    fun excluir(relatorio: String, code: String, ator: Ator) {
        catalogo(relatorio)
        exigirAtivo()
        exigirCode(code)
        val inicial = carregarLegivel(relatorio, code, ator)
        exigirEdicao(inicial, ator)
        comTrava(inicial.U_Dono ?: "") {
            val v = buscarDaTela(relatorio, code) ?: throw naoExiste()
            exigirEdicao(v, ator)
            repositorio.remover(v.Code!!)
            // Quem apaga a propria visao padrao volta ao sistema sem aviso; quem usava uma publica apagada ve o aviso.
            if (v.U_Dono == ator.dono && padroes.buscar(codePadrao(relatorio, ator.dono))?.U_Visao == v.Code) {
                gravarPadrao(relatorio, ator.dono, SISTEMA)
            }
        }
    }

    /** Copia independente: nova visao PRIVADA do ator; U_CopiaDe so registra a origem. */
    fun copiar(relatorio: String, code: String, ator: Ator, nome: String): VisaoCompleta {
        val catalogo = catalogo(relatorio)
        exigirAtivo()
        exigirCode(code)
        val nomeOk = nomeValido(nome)
        val origem = carregarLegivel(relatorio, code, ator)
        val config = origem.U_Config?.takeIf { lerConfig(it) != null } ?: invalido("A visao de origem esta ilegivel e nao pode ser copiada.")
        return comTrava(ator.dono) {
            val proprias = repositorio.listarDoDono(relatorio, ator.dono)
            exigirEspaco(proprias)
            exigirNomeLivre(proprias, relatorio, nomeOk, null)
            val nova = novaEntidade(relatorio, ator, nomeOk, Visibilidade.PRIVADA, config, origem.Code)
            gravarNova(nova)
            completa(catalogo, relatorio, nova, ator, false)
        }
    }

    /** `code` nulo = padrao do sistema. A visao tem de ser legivel pelo ator (propria ou publica), conferido sob a trava. */
    fun definirPadrao(relatorio: String, ator: Ator, code: String?): VisaoResposta {
        catalogo(relatorio)
        exigirAtivo()
        if (code != null && !CODE.matches(code)) invalido("Codigo de visao invalido.")
        comTrava(ator.dono) {
            if (code != null) carregarLegivel(relatorio, code, ator)
            gravarPadrao(relatorio, ator.dono, code ?: SISTEMA)
        }
        return minha(relatorio, ator)
    }

    // ---------------------------------------------------------------- compatibilidade com a fase 1 (/minha)

    /**
     * PUT /minha {layout} ?code=&versao=. Se a visao padrao efetiva do usuario e QUALQUER visao nomeada dele (inclusive uma chamada
     * "Minha visualizacao" e a linha antiga da fase 1), `code` e `versao` sao OBRIGATORIOS (400 sem eles) e tem de bater com o padrao
     * efetivo agora (409 `padrao_alterado` se o code for outro, 409 `versao_conflitante` se a versao estiver velha): uma aba antiga nao
     * grava em visao que nao e mais a que ela mostrava. Se o padrao e o do sistema ou a visao PUBLICA de outra pessoa, cria uma visao
     * PRIVADA "Minha visualizacao" nova (Code aleatorio; sufixo " (2)" se o nome ja existe) e a define como padrao; nesse caso, se `code`
     * vier, tem de ser o do padrao efetivo (senao 409). A visao nao e identificada pelo nome.
     */
    fun salvarMinha(relatorio: String, ator: Ator, layout: LayoutVisao, code: String? = null, versao: Int? = null): VisaoResposta {
        val catalogo = catalogo(relatorio)
        exigirAtivo()
        if (code != null && !CODE.matches(code)) invalido("Codigo de visao invalido.")
        val config = configValida(catalogo, layout)
        comTrava(ator.dono) {
            val efetivo = resolverPadrao(relatorio, ator).view
            val propria = efetivo?.takeIf { it.U_Dono == ator.dono }
            if (code != null && code != efetivo?.Code) {
                throw RelatorioVisaoException(
                    HttpStatus.CONFLICT, "padrao_alterado",
                    "A visao padrao mudou desde que voce abriu esta tela. Recarregue antes de salvar.",
                )
            }
            if (propria != null) {
                if (code == null || versao == null) {
                    invalido("A visao padrao e a visao '${nomeExibido(propria, relatorio)}': informe code e versao ao salvar (ou use PUT /visoes/{code}).")
                }
                exigirVersao(propria, versao)
                atualizar(propria, mapOf("U_Config" to config) + migracaoDeNome(propria))
            } else {
                val proprias = repositorio.listarDoDono(relatorio, ator.dono)
                exigirEspaco(proprias)
                val nova = novaEntidade(relatorio, ator, nomeLivre(proprias, relatorio, NOME_LEGADO), Visibilidade.PRIVADA, config, null)
                gravarNova(nova)
                try {
                    gravarPadrao(relatorio, ator.dono, nova.Code!!)
                } catch (e: Exception) {
                    // Sem a preferencia a visao nova ficaria orfa e cada nova tentativa criaria outra. Mas o erro pode ser resposta perdida
                    // DEPOIS de o SAP gravar: so se apaga a visao quando uma nova leitura confirma que a preferencia NAO foi aplicada.
                    val aplicada = try {
                        padroes.buscar(codePadrao(relatorio, ator.dono))?.U_Visao == nova.Code
                    } catch (e2: Exception) {
                        logger.warn("Nao foi possivel conferir a preferencia apos falha no PUT /minha; a visao {} foi mantida: {}", nova.Code, e2.message)
                        null
                    }
                    when (aplicada) {
                        true -> logger.warn("Preferencia gravada no SAP apesar do erro ({}); visao {} mantida como padrao.", e.message, nova.Code)
                        false -> {
                            try {
                                repositorio.remover(nova.Code!!)
                            } catch (e3: Exception) {
                                logger.error("Nao foi possivel desfazer a visao {} criada por PUT /minha apos falha ao gravar a preferencia: {}", nova.Code, e3.message)
                            }
                            throw e
                        }
                        null -> throw e
                    }
                }
            }
        }
        return minha(relatorio, ator)
    }

    /** DELETE /minha: so volta ao padrao do sistema (preferencia = SISTEMA). Nunca apaga visao: isso e DELETE /visoes/{code}. */
    fun redefinirMinha(relatorio: String, ator: Ator): VisaoResposta {
        catalogo(relatorio)
        exigirAtivo()
        comTrava(ator.dono) { gravarPadrao(relatorio, ator.dono, SISTEMA) }
        return minha(relatorio, ator)
    }

    // ---------------------------------------------------------------- permissao

    private fun legivel(v: RelatorioVisao, ator: Ator) = v.U_Dono == ator.dono || Visibilidade.doSap(v.U_Visib) == Visibilidade.PUBLICA

    private fun editavel(v: RelatorioVisao, ator: Ator) =
        v.U_Dono == ator.dono || (ator.admin && Visibilidade.doSap(v.U_Visib) == Visibilidade.PUBLICA)

    private fun exigirEdicao(v: RelatorioVisao, ator: Ator) {
        if (!legivel(v, ator)) throw semPermissao("Esta visao e privada.")
        if (!editavel(v, ator)) throw semPermissao("So o dono pode alterar ou apagar esta visao.")
    }

    /** Code que nao tem o formato de um Code nosso nem chega a virar consulta. */
    private fun exigirCode(code: String) {
        if (!CODE.matches(code)) throw naoExiste()
    }

    private fun buscarDaTela(relatorio: String, code: String): RelatorioVisao? =
        repositorio.buscar(code)?.takeIf { it.Code == code && it.U_Relatorio == relatorio }

    private fun carregarLegivel(relatorio: String, code: String, ator: Ator): RelatorioVisao {
        exigirCode(code)
        val v = (if (ativo) buscarDaTela(relatorio, code) else null) ?: throw naoExiste()
        if (!legivel(v, ator)) throw semPermissao("Esta visao e privada.")
        return v
    }

    private fun naoExiste() = RelatorioVisaoException(HttpStatus.NOT_FOUND, "visao_inexistente", "A visao nao existe.")

    private fun semPermissao(mensagem: String) = RelatorioVisaoException(HttpStatus.FORBIDDEN, "sem_permissao", mensagem)

    private fun exigirVersao(v: RelatorioVisao, versao: Int) {
        if ((v.U_Versao ?: 0) != versao) {
            throw RelatorioVisaoException(
                HttpStatus.CONFLICT, "versao_conflitante",
                "A visao foi alterada por outra pessoa (versao ${v.U_Versao}, voce tinha a $versao). Recarregue antes de salvar.",
            )
        }
    }

    // ---------------------------------------------------------------- padrao do usuario

    private class Resolucao(val view: RelatorioVisao?, val aviso: String?)

    /** Alvo da preferencia: sem preferencia, a linha pessoal da fase 1 (se existir); SISTEMA/vazio = nenhum; senao o Code gravado. */
    private fun alvoDaPreferencia(pref: RelatorioVisaoPreferencia?, relatorio: String, ator: Ator): String? =
        if (pref == null) codeLegado(relatorio, ator.dono) else pref.U_Visao?.takeIf { it.isNotEmpty() && it != SISTEMA }

    private fun resolverPadrao(relatorio: String, ator: Ator): Resolucao {
        if (!ativo) return Resolucao(null, null)
        val pref = padroes.buscar(codePadrao(relatorio, ator.dono))
        val alvo = alvoDaPreferencia(pref, relatorio, ator) ?: return Resolucao(null, null)
        val v = if (CODE.matches(alvo)) buscarDaTela(relatorio, alvo) else null
        if (v != null && legivel(v, ator)) return Resolucao(v, null)
        // Sem preferencia gravada e sem a linha da fase 1: padrao do sistema, sem aviso. Com preferencia: a visao sumiu ou ficou privada.
        return Resolucao(null, if (pref == null) null else AVISO_PADRAO_INDISPONIVEL)
    }

    private fun codigoPadrao(relatorio: String, ator: Ator, visiveis: Set<String?>): String? =
        alvoDaPreferencia(padroes.buscar(codePadrao(relatorio, ator.dono)), relatorio, ator)?.takeIf { it in visiveis }

    private fun gravarPadrao(relatorio: String, dono: String, valor: String) {
        val code = codePadrao(relatorio, dono)
        if (padroes.buscar(code) == null) {
            try {
                padroes.criar(RelatorioVisaoPreferencia(Code = code, Name = code, U_Relatorio = relatorio, U_Dono = dono, U_Visao = valor))
                return
            } catch (ex: RelatorioVisaoDuplicadaException) {
                // outra chamada criou a linha no meio: cai para a atualizacao
            }
        }
        padroes.atualizar(code, mapOf("U_Visao" to valor))
    }

    // ---------------------------------------------------------------- gravacao

    private fun novaEntidade(
        relatorio: String, ator: Ator, nome: String, visibilidade: Visibilidade, config: String, copiaDe: String?,
    ) = RelatorioVisao(
        Code = novoCode(),
        Name = nome,
        U_Relatorio = relatorio,
        U_Dono = ator.dono,
        U_DonoNome = ator.nome?.take(100),
        U_Visib = visibilidade.sap,
        U_CopiaDe = copiaDe,
        U_Versao = 1,
        U_Alterado = agora(),
        U_Config = config,
    )

    /** Code novo e aleatorio; se bater numa chave que ja existe (improvavel: 120 bits), sorteia outro. */
    private fun gravarNova(e: RelatorioVisao) {
        var tentativa = 0
        while (true) {
            try {
                repositorio.criar(e)
                return
            } catch (ex: RelatorioVisaoDuplicadaException) {
                if (++tentativa >= 3) {
                    throw RelatorioVisaoException(HttpStatus.CONFLICT, "visao_duplicada", "Nao foi possivel criar a visao agora; tente de novo.")
                }
                e.Code = novoCode()
            }
        }
    }

    /** PATCH parcial: so os campos pedidos + versao e data; `v` fica igual ao que foi gravado. */
    private fun atualizar(v: RelatorioVisao, campos: Map<String, Any?>) {
        val nova = (v.U_Versao ?: 0) + 1
        val data = agora()
        repositorio.atualizar(v.Code!!, campos + mapOf("U_Versao" to nova, "U_Alterado" to data))
        campos["Name"]?.let { v.Name = it as String }
        campos["U_Visib"]?.let { v.U_Visib = it as String }
        campos["U_Config"]?.let { v.U_Config = it as String }
        v.U_Versao = nova
        v.U_Alterado = data
    }

    private fun agora() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))

    // ---------------------------------------------------------------- linha antiga da fase 1

    /** A linha da fase 1 guarda Name = Code: ao gravar ela passa a se chamar "Minha visualizacao". */
    private fun migracaoDeNome(v: RelatorioVisao): Map<String, Any?> =
        if (v.Name.isNullOrBlank() || v.Name == v.Code) mapOf("Name" to NOME_LEGADO) else mapOf()

    // ---------------------------------------------------------------- nome

    private fun nomeValido(nome: String): String {
        val n = Formula.aparar(nome)
        if (n.isEmpty() || n.length > MAX_NOME) invalido("O nome da visao deve ter de 1 a $MAX_NOME caracteres.")
        if (n.codePoints().anyMatch { Formula.ehInvisivel(it) }) invalido("O nome da visao nao pode ter caracteres de controle ou invisiveis.")
        return n
    }

    /** A linha da fase 1 guarda Name = Code; para o usuario ela aparece como "Minha visualizacao". */
    private fun nomeExibido(v: RelatorioVisao, relatorio: String): String =
        if (v.Name.isNullOrBlank() || (v.Name == v.Code && v.Code == codeLegado(relatorio, v.U_Dono ?: ""))) NOME_LEGADO else v.Name!!

    private fun exigirNomeLivre(proprias: List<RelatorioVisao>, relatorio: String, nome: String, ignorar: String?) {
        if (proprias.any { it.Code != ignorar && nomeExibido(it, relatorio).lowercase(Locale.ROOT) == nome.lowercase(Locale.ROOT) }) {
            throw RelatorioVisaoException(HttpStatus.CONFLICT, "nome_em_uso", "Voce ja tem uma visao chamada '$nome' neste relatorio.")
        }
    }

    /** `base`, ou `base (2)`, `base (3)`... o primeiro que o usuario ainda nao usa. */
    private fun nomeLivre(proprias: List<RelatorioVisao>, relatorio: String, base: String): String {
        val usados = proprias.map { nomeExibido(it, relatorio).lowercase(Locale.ROOT) }.toSet()
        return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base ($it)" }.first { it.lowercase(Locale.ROOT) !in usados }
    }

    private fun exigirEspaco(proprias: List<RelatorioVisao>) {
        if (proprias.size >= MAX_PROPRIAS) invalido("Limite de $MAX_PROPRIAS visoes por relatorio atingido. Apague alguma antes de criar outra.")
    }

    // ---------------------------------------------------------------- layout

    private fun catalogo(relatorio: String) = catalogos[relatorio]
        ?: throw RelatorioVisaoException(HttpStatus.NOT_FOUND, "relatorio_desconhecido", "Relatorio '$relatorio' nao existe.")

    private fun exigirAtivo() {
        if (!ativo) throw RelatorioVisaoException(
            HttpStatus.CONFLICT, "visao_desativada",
            "Salvar o layout das colunas ainda nao esta habilitado neste ambiente (fields.relatorio-visao).",
        )
    }

    private fun invalido(mensagem: String): Nothing = throw RelatorioVisaoException(HttpStatus.BAD_REQUEST, "visao_invalida", mensagem)

    /** Valida (colunas, calculadas, formulas) e devolve o JSON que vai no U_Config. */
    private fun configValida(catalogo: CatalogoRelatorio, layout: LayoutVisao): String {
        val calculadas = validar(catalogo, layout)
        val config = mapper.writeValueAsString(layout.copy(v = 1, calculadas = calculadas))
        if (config.toByteArray().size > MAX_CONFIG_BYTES) invalido("A configuracao da visao e grande demais (maximo 64 KB).")
        return config
    }

    private fun validar(catalogo: CatalogoRelatorio, layout: LayoutVisao): List<ColunaCalculada> {
        if (layout.v != 1) invalido("Versao de layout nao suportada: ${layout.v}.")
        val calculadas = try {
            ColunasCalculadasValidador.validar(layout.calculadas, catalogo)
        } catch (e: CalculadaInvalidaException) {
            invalido(e.message)
        }
        val conhecidos = catalogo.campos.map { it.id }.toSet() + calculadas.map { it.id }
        val vistos = mutableSetOf<String>()
        for (coluna in layout.colunas) {
            if (coluna.id !in conhecidos) invalido("Coluna desconhecida: '${coluna.id.take(40)}'.")
            if (!vistos.add(coluna.id)) invalido("Coluna repetida: '${coluna.id.take(40)}'.")
            if (coluna.cor != null && !COR.matches(coluna.cor)) invalido("Cor invalida na coluna '${coluna.id.take(40)}': use #RRGGBB.")
        }
        calculadas.firstOrNull { it.id !in vistos }?.let { invalido("A coluna calculada '${it.nome}' precisa aparecer em colunas.") }
        return calculadas
    }

    private fun lerConfig(json: String): LayoutVisao? = try {
        mapper.readValue(json, LayoutVisao::class.java)
    } catch (e: Exception) {
        logger.warn("Visao salva ilegivel, voltando ao layout padrao: {}", e.message)
        null
    }

    /** Descarta colunas que sairam do catalogo e acrescenta, visiveis, as que entraram depois do salvamento. */
    private fun mesclar(catalogo: CatalogoRelatorio, salvo: LayoutVisao): LayoutVisao {
        val calculadas = salvo.calculadas.distinctBy { it.id }
        val conhecidos = catalogo.campos.map { it.id }.toSet() + calculadas.map { it.id }
        val mantidas = salvo.colunas.filter { it.id in conhecidos }.distinctBy { it.id }
        val novas = (catalogo.campos.map { it.id } + calculadas.map { it.id }).filter { id -> mantidas.none { it.id == id } }.map { ColunaLayout(it) }
        return LayoutVisao(1, mantidas + novas, calculadas)
    }

    private fun padrao(catalogo: CatalogoRelatorio) = LayoutVisao(1, catalogo.campos.map { ColunaLayout(it.id) })

    private fun resposta(catalogo: CatalogoRelatorio, layout: LayoutVisao, salvo: Boolean, visao: VisaoInfo?, aviso: String?) =
        VisaoResposta(CatalogoResposta(catalogo.id, catalogo.campos), layout, salvo, visao, aviso)

    /** A origem da copia so e informada a quem consegue ler a origem (a visao de origem pode ter ficado privada). */
    private fun copiaLegivel(v: RelatorioVisao, ator: Ator): String? {
        val origem = v.U_CopiaDe?.takeIf { CODE.matches(it) } ?: return null
        val o = repositorio.buscar(origem)?.takeIf { it.Code == origem && it.U_Relatorio == v.U_Relatorio } ?: return null
        return if (legivel(o, ator)) origem else null
    }

    private fun info(v: RelatorioVisao, relatorio: String, ator: Ator, padrao: Boolean, copiaDe: String?) = VisaoInfo(
        code = v.Code!!,
        nome = nomeExibido(v, relatorio),
        visibilidade = Visibilidade.doSap(v.U_Visib),
        dono = v.U_Dono ?: "",
        donoNome = v.U_DonoNome,
        minha = v.U_Dono == ator.dono,
        podeEditar = editavel(v, ator),
        padrao = padrao,
        versao = v.U_Versao ?: 0,
        alterado = v.U_Alterado,
        copiaDe = copiaDe,
    )

    private fun completa(catalogo: CatalogoRelatorio, relatorio: String, v: RelatorioVisao, ator: Ator, padrao: Boolean): VisaoCompleta {
        val salvo = v.U_Config?.let { lerConfig(it) }
        return VisaoCompleta(
            CatalogoResposta(catalogo.id, catalogo.campos),
            info(v, relatorio, ator, padrao, copiaLegivel(v, ator)),
            salvo?.let { mesclar(catalogo, it) } ?: padrao(catalogo),
        )
    }

    companion object {
        const val MAX_CONFIG_BYTES = 64 * 1024
        const val MAX_NOME = 60
        const val MAX_PROPRIAS = 50

        /** Teto das visoes publicas devolvidas na listagem; passando dele a resposta traz X-Visoes-Truncada: true. */
        const val MAX_PUBLICAS = 1000
        const val SISTEMA = "SISTEMA"
        const val NOME_LEGADO = "Minha visualização"
        const val AVISO_PADRAO_INDISPONIVEL =
            "A visão padrão que você usava não está mais disponível (foi excluída ou deixou de ser pública). Usando o padrão do sistema."
        private val COR = Regex("^#[0-9a-fA-F]{6}$")
        private val CODE = Regex("^[0-9a-f]{30}$")

        /** Code da linha pessoal da fase 1: hash deterministico de "relatorio|dono" (30 hex). So serve para ACHAR essa linha antiga. */
        fun code(relatorio: String, dono: String): String = chave("$relatorio|$dono")

        fun codeLegado(relatorio: String, dono: String) = code(relatorio, dono)

        /** Code da preferencia de visao padrao (uma por relatorio + dono). */
        fun codePadrao(relatorio: String, dono: String): String = chave("padrao|$relatorio|$dono")

        /** Code de visao nova (inclusive a pessoal recriada): 120 bits aleatorios em hex, nunca reaproveita o de uma visao apagada. */
        fun novoCode(): String = UUID.randomUUID().toString().replace("-", "").take(30)

        // Hash NAO-criptografico (FNV-1a 128 bits): so deriva um Code deterministico de 30 hex do texto, para
        // reencontrar a linha pessoal e a preferencia de padrao no UDT (Code tem no maximo 30 chars). Nao protege nada.
        private val FNV_OFFSET = BigInteger("6c62272e07bb014262b821756295c58d", 16)
        private val FNV_PRIME = BigInteger("0000000001000000000000000000013b", 16)
        private val FNV_MOD = BigInteger.ONE.shiftLeft(128)

        private fun chave(texto: String): String {
            var h = FNV_OFFSET
            for (b in texto.toByteArray(Charsets.UTF_8))
                h = h.xor(BigInteger.valueOf((b.toInt() and 0xff).toLong())).multiply(FNV_PRIME).mod(FNV_MOD)
            return h.toString(16).padStart(32, '0').take(30)
        }
    }
}
