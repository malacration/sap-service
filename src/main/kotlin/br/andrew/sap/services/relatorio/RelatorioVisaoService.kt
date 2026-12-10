package br.andrew.sap.services.relatorio

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.relatorio.CatalogoRelatorio
import br.andrew.sap.model.relatorio.CatalogoResposta
import br.andrew.sap.model.relatorio.ColunaCalculada
import br.andrew.sap.model.relatorio.ColunaLayout
import br.andrew.sap.model.relatorio.LayoutVisao
import br.andrew.sap.model.relatorio.RelatorioVisao
import br.andrew.sap.model.relatorio.VisaoResposta
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.fiscal.NotaFiscalLoteCessionariaService
import br.andrew.sap.services.security.AuthService
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** O create bateu numa chave que ja existe (Code deterministico gravado por outra chamada). */
class RelatorioVisaoDuplicadaException(causa: Throwable) : RuntimeException(causa.message, causa)

class RelatorioVisaoException(val status: HttpStatus, val erro: String, override val message: String) : RuntimeException(message)

/** Onde as visoes ficam. Separado do servico para a regra poder ser testada sem chamar o SAP. */
interface RelatorioVisaoRepositorio {
    fun buscar(code: String): RelatorioVisao?
    /** @throws RelatorioVisaoDuplicadaException so quando existe=false e o SAP recusa por chave repetida; o resto sobe como veio. */
    fun gravar(entidade: RelatorioVisao, existe: Boolean)
    fun remover(code: String)
}

@Service
class RelatorioVisaoSapRepositorio(
    env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService,
) : EntitiesService<RelatorioVisao>(env, restTemplate, authService), RelatorioVisaoRepositorio {

    override fun path(): String = "/b1s/v1/REL_VISAO"

    override fun buscar(code: String): RelatorioVisao? =
        get(Filter(Predicate("Code", code, Condicao.EQUAL))).tryGetValues<RelatorioVisao>().firstOrNull()

    override fun gravar(entidade: RelatorioVisao, existe: Boolean) {
        if (existe) {
            update(entidade, entidade.Code!!)
            return
        }
        try {
            save(entidade)
        } catch (e: Exception) {
            if (NotaFiscalLoteCessionariaService.chaveRepetida(e)) throw RelatorioVisaoDuplicadaException(e)
            throw e
        }
    }

    override fun remover(code: String) {
        delete("'$code'")
    }
}

/**
 * Visao personal por usuario de um relatorio. Sem a flag `fields.relatorio-visao` o UDO nao existe:
 * a leitura devolve o layout padrao e a gravacao e recusada com mensagem clara.
 */
@Service
class RelatorioVisaoService(
    private val repositorio: RelatorioVisaoRepositorio,
    catalogos: List<CatalogoRelatorio>,
    private val mapper: ObjectMapper,
    @Value("\${fields.relatorio-visao:false}") private val ativo: Boolean = false,
) {
    private val logger = LoggerFactory.getLogger(RelatorioVisaoService::class.java)
    private val catalogos = catalogos.associateBy { it.id }

    fun obter(relatorio: String, dono: String): VisaoResposta {
        val catalogo = catalogo(relatorio)
        val entidade = if (ativo) repositorio.buscar(code(relatorio, dono)) else null
        val salvo = entidade?.U_Config?.let { lerConfig(it) }
        return resposta(catalogo, salvo?.let { mesclar(catalogo, it) } ?: padrao(catalogo), salvo != null)
    }

    fun salvar(relatorio: String, dono: String, donoNome: String?, layout: LayoutVisao): VisaoResposta {
        val catalogo = catalogo(relatorio)
        exigirAtivo()
        val calculadas = validar(catalogo, layout)
        val config = mapper.writeValueAsString(layout.copy(v = 1, calculadas = calculadas))
        if (config.toByteArray().size > MAX_CONFIG_BYTES) invalido("A configuracao da visao e grande demais (maximo 64 KB).")

        val code = code(relatorio, dono)
        val atual = repositorio.buscar(code)
        val entidade = RelatorioVisao(
            Code = code,
            Name = code,
            U_Relatorio = relatorio,
            U_Dono = dono,
            U_DonoNome = donoNome?.take(100),
            U_Visib = "P",
            U_Versao = (atual?.U_Versao ?: 0) + 1,
            U_Alterado = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")),
            U_Config = config,
        )
        try {
            repositorio.gravar(entidade, existe = atual != null)
        } catch (e: RelatorioVisaoDuplicadaException) {
            // Primeiro salvamento em duas abas ao mesmo tempo: o Code e deterministico, entao o segundo POST
            // bate na chave duplicada. Grava por cima da linha que o outro criou (o ultimo salvamento vale).
            val criada = repositorio.buscar(code) ?: throw e
            entidade.U_Versao = (criada.U_Versao ?: 0) + 1
            repositorio.gravar(entidade, existe = true)
        }
        return obter(relatorio, dono)
    }

    /** Volta ao layout padrao apagando a visao do usuario. */
    fun redefinir(relatorio: String, dono: String): VisaoResposta {
        val catalogo = catalogo(relatorio)
        exigirAtivo()
        val code = code(relatorio, dono)
        if (repositorio.buscar(code) != null) repositorio.remover(code)
        return resposta(catalogo, padrao(catalogo), false)
    }

    private fun catalogo(relatorio: String) = catalogos[relatorio]
        ?: throw RelatorioVisaoException(HttpStatus.NOT_FOUND, "relatorio_desconhecido", "Relatorio '$relatorio' nao existe.")

    private fun exigirAtivo() {
        if (!ativo) throw RelatorioVisaoException(
            HttpStatus.CONFLICT, "visao_desativada",
            "Salvar o layout das colunas ainda nao esta habilitado neste ambiente (fields.relatorio-visao).",
        )
    }

    private fun invalido(mensagem: String): Nothing = throw RelatorioVisaoException(HttpStatus.BAD_REQUEST, "visao_invalida", mensagem)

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

    private fun resposta(catalogo: CatalogoRelatorio, layout: LayoutVisao, salvo: Boolean) =
        VisaoResposta(CatalogoResposta(catalogo.id, catalogo.campos), layout, salvo)

    companion object {
        const val MAX_CONFIG_BYTES = 64 * 1024
        private val COR = Regex("^#[0-9a-fA-F]{6}$")

        /**
         * Code da linha pessoal: sha1 de "relatorio|dono". O Code do cadastro mestre tem 30
         * posicoes, entao vai so o inicio do hash (120 bits).
         */
        fun code(relatorio: String, dono: String): String =
            MessageDigest.getInstance("SHA-1").digest("$relatorio|$dono".toByteArray())
                .joinToString("") { "%02x".format(it) }.take(30)
    }
}
