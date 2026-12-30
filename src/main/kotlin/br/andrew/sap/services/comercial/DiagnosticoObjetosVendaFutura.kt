package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import org.springframework.beans.factory.annotation.Autowired
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.model.exceptions.NotFoundException
import br.andrew.sap.model.entity.UserDefinedObject
import br.andrew.sap.model.sap.sistema.TableMd
import br.andrew.sap.services.structs.QuerysServices
import br.andrew.sap.services.structs.UserFieldsMDService
import br.andrew.sap.services.structs.UserObjectsMDService
import br.andrew.sap.services.structs.UserTablesMDService
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.stereotype.Component

/** Read-only diagnostic: metadata errors are reported separately from confirmed missing objects. */
@Component
@Profile("!test")
class DiagnosticoObjetosVendaFutura private constructor(
    private val fields: UserFieldsMDService,
    private val tables: UserTablesMDService,
    private val objects: UserObjectsMDService,
    private val views: QuerysServices,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) {
    @Autowired
    constructor(env: SapEnvrioment, config: RestTemplateConfig) : this(env, config.diagnosticoRestTemplate())

    private constructor(env: SapEnvrioment, rest: org.springframework.web.client.RestTemplate) : this(
        UserFieldsMDService(env, rest, AuthService(env, rest)),
        UserTablesMDService(env, rest, AuthService(env, rest)),
        UserObjectsMDService(rest, env, AuthService(env, rest)),
        QuerysServices(env, rest, AuthService(env, rest)), Unit)

    internal constructor(fields: UserFieldsMDService, tables: UserTablesMDService, objects: UserObjectsMDService,
                         views: QuerysServices) : this(fields, tables, objects, views, Unit)

    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    fun iniciar() {
        Thread({ verificar() }, "diagnostico-metadados-vf").apply { isDaemon = true }.start()
    }

    internal fun verificar() {
        val ausentes = mutableListOf<String>()
        val falhas = mutableListOf<String>()
        fun consultar(nome: String, existe: () -> Boolean) {
            try { if (!existe()) ausentes += nome }
            catch (e: Exception) { falhas += "$nome (${e.message})" }
        }
        CAMPOS.forEach { (tabela, nome) ->
            consultar("$tabela.U_$nome") {
                fields.get(Filter(mutableListOf(Predicate("Name", nome, Condicao.EQUAL),
                    Predicate("TableName", tabela, Condicao.EQUAL)))).tryGetValues<FieldMd>().isNotEmpty()
            }
        }
        TABELAS.forEach { nome ->
            consultar("UDT @$nome") {
                tables.get(Filter(mutableListOf(Predicate("TableName", nome, Condicao.EQUAL))))
                    .tryGetValues<TableMd>().isNotEmpty()
            }
            consultar("UDO $nome") {
                objects.get(Filter(mutableListOf(Predicate("Code", nome, Condicao.EQUAL))))
                    .tryGetValues<UserDefinedObject>().isNotEmpty()
            }
        }
        // com sql=false o boot nao grava as views, e uma view recusada pelo SAP so aparecia como 404 na tela
        val nomesViews = nomesDasViews()
        nomesViews.forEach { nome ->
            consultar("view $nome") {
                try { views.getById("'$nome'"); true } catch (e: NotFoundException) { false }
            }
        }
        if (ausentes.isEmpty() && falhas.isEmpty())
            log.info("Venda futura: {} campos, {} tabelas/UDOs e {} views conferidos no SAP, nada ausente",
                CAMPOS.size, TABELAS.size, nomesViews.size)
        if (ausentes.isNotEmpty()) log.error("Venda futura: objetos SAP ausentes: {}", ausentes.joinToString())
        if (falhas.isNotEmpty()) log.error("Venda futura: nao foi possivel verificar metadados SAP: {}", falhas.joinToString())
    }

    companion object {
        internal fun nomesDasViews(): List<String> = PathMatchingResourcePatternResolver()
            .getResources("classpath:/views/**/*.sql").mapNotNull { it.filename }.sorted()

        internal val TABELAS = listOf("LIB_DESCONTO", "AR_CF_ADT_VINCULO", "AR_CF_EVENTO")
        internal val CAMPOS = buildList {
            addAll(listOf("@AR_CONTRATO_FUTURO" to "tipoFrete", "@AR_CF_LINHA" to "idTabela",
                "OINV" to "vencimento_original", "OINV" to "operacao_portal", "ORIN" to "operacao_portal", "OINV" to "vf_contexto",
                "ORIN" to "vf_contexto", "OINV" to "lib_desconto",
                "@TRAVA_REGRA" to "Papel"))
            listOf("OINV", "@AR_CONTRATO_FUTURO").forEach { tabela ->
                listOf("criado_por", "criado_sap", "criado_email", "criado_em", "alterado_por",
                    "alterado_sap", "alterado_email", "alterado_em").forEach { add(tabela to "portal_$it") }
            }
            mapOf(
                "@LIB_DESCONTO" to listOf("regra", "tipoDoc", "docEntry", "autorizacao", "cardCode", "filial",
                    "liberadoPor", "liberadoPorId", "solicitante", "solicitanteId", "criadoEm", "hora", "status", "tetoLiberado", "itens"),
                "@AR_CF_ADT_VINCULO" to listOf("Contrato", "Tipo", "NovoEntry", "NovoNum", "NovoValor", "Antigos",
                    "Devolucoes", "Saldo", "Diferenca", "Usuario", "UsuarioId", "Data", "Hora"),
                "@AR_CF_EVENTO" to listOf("Contrato", "Tipo", "Nome", "Usuario", "EmpId", "SlpCode", "Email", "Data",
                    "Hora", "DocTipo", "DocEntry", "DocNum", "Valor", "FreteAntes", "FreteDepois", "Detalhe"),
            ).forEach { (tabela, nomes) -> nomes.forEach { add(tabela to it) } }
        }
    }
}
