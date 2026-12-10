package br.andrew.sap.model.relatorio

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming

/**
 * Visao de um relatorio (hoje so a personal de cada usuario: colunas visiveis, ordem e cor), guardada no
 * SAP como UDO `REL_VISAO` (/b1s/v1/REL_VISAO). Os campos de copia, visibilidade e versao existem
 * desde ja para as visoes compartilhadas; a fase 1 so grava a linha pessoal (U_Visib = P).
 */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
class RelatorioVisao(
    var Code: String? = null,
    var Name: String? = null,
    var U_Relatorio: String? = null,
    var U_Dono: String? = null,
    var U_DonoNome: String? = null,
    var U_Visib: String? = "P",
    var U_CopiaDe: String? = null,
    var U_Versao: Int? = null,
    var U_Alterado: String? = null,
    var U_Config: String? = null,
)

enum class TipoCampo { QUANTIDADE, TEXTO }

/** Coluna que o usuario pode mostrar, esconder, reordenar e pintar. `id` e o nome da propriedade no JSON do relatorio. */
data class CampoCatalogo(
    val id: String,
    val rotulo: String,
    val tipo: TipoCampo,
    /** O que abrir ao clicar na celula (ex.: o parametro `detalhe` do relatorio); nulo = nao tem drill-down. */
    val detalhe: String? = null,
)

/** Um relatorio que aceita visao por usuario registra um bean desta interface. */
interface CatalogoRelatorio {
    val id: String
    val campos: List<CampoCatalogo>
}

data class ColunaLayout(val id: String, val visivel: Boolean = true, val cor: String? = null)

/** Config v1 como vai no U_Config. `calculadas` fica reservado para a fase de colunas calculadas. */
data class LayoutVisao(
    val v: Int = 1,
    val colunas: List<ColunaLayout> = listOf(),
    val calculadas: List<Any> = listOf(),
)

data class CatalogoResposta(val id: String, val campos: List<CampoCatalogo>)

data class VisaoResposta(val catalogo: CatalogoResposta, val layout: LayoutVisao, val salvo: Boolean)
