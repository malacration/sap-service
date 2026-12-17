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
 * [tabela]/[nome] = UserFieldsMD; [entidadeSonda] = entidade do Service Layer em que um $select do campo
 * prova que o metadado dele ja conhece o campo (linha de UDO nao tem como, fica so no UserFieldsMD).
 */
enum class CampoNovoVendaFutura(val tabela: String, val nome: String, val entidadeSonda: String?) {
    TIPO_FRETE("@AR_CONTRATO_FUTURO", "tipoFrete", "AR_CONTRATO_FUTURO"),
    ID_TABELA_LINHA("@AR_CF_LINHA", "idTabela", null),
    VENCIMENTO_ORIGINAL("OINV", "vencimento_original", "DownPayments");

    val propriedade: String get() = "U_$nome"
}

object CamposNovosVendaFutura {
    private val confirmados: MutableSet<CampoNovoVendaFutura> = ConcurrentHashMap.newKeySet()
    @Volatile private var exigeConfirmacao = false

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

    /** So para teste: o estado e global (o Jackson instancia o filtro sem contexto do Spring). */
    fun reiniciar() {
        confirmados.clear()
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
