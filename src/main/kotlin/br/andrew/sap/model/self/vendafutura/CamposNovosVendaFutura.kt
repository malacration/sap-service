package br.andrew.sap.model.self.vendafutura

import java.util.concurrent.ConcurrentHashMap

/**
 * UDFs da venda futura que o portal grava mas que podem ainda nao existir no SAP: sao criados no boot
 * (ContratoVendaFuturaConfiguration, so com fields.vf=true) e, mesmo criados, o Service Layer pode seguir
 * com o metadado velho ate reiniciar. Mandar um campo que o Service Layer nao conhece recusa o documento
 * inteiro - e o contrato, a troca e o boleto deixariam de ser gravados.
 *
 * Por isso, quando a SondaCamposNovosVendaFutura esta no ar (todo perfil menos test), cada campo sai do JSON
 * enquanto ela nao o confirmar. Sem a sonda (testes, ferramentas) nada e filtrado: o JSON segue como sempre foi
 * e as idas e voltas por JSON (OData.tryGetValue, fixtures) nao perdem campo. Desligado, o portal se comporta
 * como antes do campo existir:
 *  - U_tipoFrete: a troca resolve pelo Incoterms do pedido de origem a cada vez;
 *  - U_idTabela da linha do contrato: a comissao/teto cai no PriceList do pedido, como em contrato antigo;
 *  - U_vencimento_original: o boleto da troca sai sem o vencimento original e a inadimplencia usa a view v1.
 *
 * [tabela]/[nome] = UserFieldsMD. [entidadeSonda] = entidade do Service Layer que prova que o metadado DELE
 * ja conhece o campo: no cabecalho, um $select do campo responde 200; em linha de UDO ([colecaoSonda]) nao
 * ha $select de propriedade da linha, entao vale um contrato lido com as linhas em que a linha traz a
 * propriedade (o Service Layer devolve todo UDF que conhece, mesmo nulo). Sem contrato ou sem linha para
 * conferir, nao confirma (fail-closed).
 */
enum class CampoNovoVendaFutura(val tabela: String, val nome: String, val entidadeSonda: String,
                                val colecaoSonda: String? = null) {
    TIPO_FRETE("@AR_CONTRATO_FUTURO", "tipoFrete", "AR_CONTRATO_FUTURO"),
    ID_TABELA_LINHA("@AR_CF_LINHA", "idTabela", "AR_CONTRATO_FUTURO", "AR_CF_LINHACollection"),
    VENCIMENTO_ORIGINAL("OINV", "vencimento_original", "DownPayments");

    val propriedade: String get() = "U_$nome"
}

object CamposNovosVendaFutura {
    private val confirmados: MutableSet<CampoNovoVendaFutura> = ConcurrentHashMap.newKeySet()
    /** A sonda viu que o campo NAO esta no UserFieldsMD (coluna nao existe no banco). Desconhecido != ausente. */
    private val ausentesNoBanco: MutableSet<CampoNovoVendaFutura> = ConcurrentHashMap.newKeySet()
    @Volatile private var exigeConfirmacao = false

    fun ausenteNoBanco(campo: CampoNovoVendaFutura): Boolean = campo in ausentesNoBanco

    /** Resultado da consulta ao UserFieldsMD pela sonda. */
    fun registrarNoBanco(campo: CampoNovoVendaFutura, existe: Boolean) {
        if (existe) ausentesNoBanco -= campo else ausentesNoBanco += campo
    }

    /** Vai ao SAP? Sem [exigirConfirmacao] todos vao (comportamento de antes). */
    fun ativo(campo: CampoNovoVendaFutura): Boolean = !exigeConfirmacao || campo in confirmados

    /** Chamado pela sonda ao subir, antes de qualquer schedule ou requisicao: dai em diante so vai o confirmado. */
    fun exigirConfirmacao() {
        exigeConfirmacao = true
    }

    fun ativar(campo: CampoNovoVendaFutura) {
        confirmados += campo
    }

    fun pendentes(): List<CampoNovoVendaFutura> = CampoNovoVendaFutura.entries.filter { it !in confirmados }

    /**
     * Campos do contrato que o Service Layer devolveu em [corpo] (resposta de AR_CONTRATO_FUTURO: um contrato, ou
     * {"value": [...]}, como mapa, lista ou texto JSON). A chave presente, mesmo com valor nulo, prova que o
     * metadado do Service Layer conhece o campo. Campo de linha so conta se alguma linha o trouxer.
     */
    fun evidenciasDoContrato(corpo: Any?): Set<CampoNovoVendaFutura> {
        val contratos = try {
            when (val raiz = if (corpo is String) leitor.readValue(corpo, Any::class.java) else corpo) {
                is Map<*, *> -> (raiz["value"] as? List<*>)
                    ?: (raiz["value"] as? String)?.let { leitor.readValue(it, List::class.java) }
                    ?: listOf(raiz)
                is List<*> -> raiz
                else -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }.filterIsInstance<Map<*, *>>()
        return CampoNovoVendaFutura.entries.filter { it.entidadeSonda == "AR_CONTRATO_FUTURO" }.filter { campo ->
            contratos.any { c ->
                val colecao = campo.colecaoSonda
                if (colecao == null) c.containsKey(campo.propriedade)
                else (c[colecao] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().any { it.containsKey(campo.propriedade) }
            }
        }.toSet()
    }

    /**
     * Resposta do Service Layer com o contrato: o campo que veio nela esta no metadado dele, entao liga. Assim o
     * contrato lido com o valor gravado volta inteiro no PUT da troca mesmo se a sonda falhou (o PUT substitui o
     * contrato: campo omitido seria apagado). Nunca lanca: so pode ligar, nao atrapalha a leitura.
     */
    fun registrarLeituraDoContrato(corpo: Any?) {
        try {
            evidenciasDoContrato(corpo).forEach { ativar(it) }
        } catch (e: Exception) {
            // leitura do contrato nao depende disto
        }
    }

    private val leitor = br.andrew.sap.infrastructure.json.JacksonMappers.plain()

    /** So para teste: o estado e global (o Jackson instancia o filtro sem contexto do Spring). */
    fun reiniciar() {
        confirmados.clear()
        ausentesNoBanco.clear()
        exigeConfirmacao = false
    }
}

/**
 * Filtro do @JsonInclude(CUSTOM): o Jackson omite o campo quando equals(valor) e true. Omite tambem nulo e
 * texto vazio, como o NON_EMPTY das classes em que o campo esta.
 */
abstract class OmiteCampoNovo(private val campo: CampoNovoVendaFutura) {
    override fun equals(other: Any?): Boolean =
        other == null || (other is String && other.isEmpty()) || !CamposNovosVendaFutura.ativo(campo)

    override fun hashCode(): Int = campo.hashCode()
}

class OmiteTipoFrete : OmiteCampoNovo(CampoNovoVendaFutura.TIPO_FRETE)
class OmiteIdTabelaLinha : OmiteCampoNovo(CampoNovoVendaFutura.ID_TABELA_LINHA)
class OmiteVencimentoOriginal : OmiteCampoNovo(CampoNovoVendaFutura.VENCIMENTO_ORIGINAL)
