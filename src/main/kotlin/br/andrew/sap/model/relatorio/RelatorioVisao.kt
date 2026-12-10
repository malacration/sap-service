package br.andrew.sap.model.relatorio

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.exc.StreamReadException
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.fasterxml.jackson.databind.exc.MismatchedInputException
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

/** `casas` so aceita literal inteiro do JSON (4.9, "4", true e null nao viram 4/0); ausente = 2. */
class CasasDeserializer : JsonDeserializer<Int>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Int {
        if (p.currentToken() != JsonToken.VALUE_NUMBER_INT) throw MismatchedInputException.from(p, Int::class.java, "casas deve ser um inteiro de 0 a 4")
        return try { p.intValue } catch (e: StreamReadException) { throw MismatchedInputException.from(p, Int::class.java, "casas deve ser um inteiro de 0 a 4") }
    }

    /** Campo ausente (diferente de null explicito) vale o padrao. */
    override fun getAbsentValue(ctxt: DeserializationContext): Int = 2

    override fun getNullValue(ctxt: DeserializationContext): Int =
        throw MismatchedInputException.from(ctxt.parser, Int::class.java, "casas nao pode ser nulo")
}

/**
 * Coluna calculada pelo usuario. A formula usa {idDaColuna} para referenciar campos QUANTIDADE do catalogo ou
 * outras calculadas da mesma visao; o backend so valida, quem calcula e o front. Decimal da formula e sempre '.'.
 */
data class ColunaCalculada(
    val id: String,
    val nome: String,
    val formula: String,
    val cor: String? = null,
    @param:JsonDeserialize(using = CasasDeserializer::class)
    val casas: Int = 2,
)

/** Config v1 como vai no U_Config. Cada id de `calculadas` tambem aparece uma vez em `colunas` (ordem e visibilidade). */
data class LayoutVisao(
    val v: Int = 1,
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val colunas: List<ColunaLayout> = listOf(),
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val calculadas: List<ColunaCalculada> = listOf(),
)

data class CatalogoResposta(val id: String, val campos: List<CampoCatalogo>)

/**
 * `visao` e `aviso` so vem preenchidos no GET /minha: a visao que esta valendo como padrao (nula = padrao do sistema)
 * e, quando a visao padrao do usuario sumiu ou deixou de ser publica, o aviso de que voltou ao padrao do sistema.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
data class VisaoResposta(
    val catalogo: CatalogoResposta,
    val layout: LayoutVisao,
    val salvo: Boolean,
    val visao: VisaoInfo? = null,
    val aviso: String? = null,
)

/** Visibilidade da visao: guardada em U_Visib como P (privada, so o dono) ou U (publica). A linha da fase 1 tem P. */
enum class Visibilidade(val sap: String) {
    PRIVADA("P"), PUBLICA("U");

    companion object {
        fun doSap(valor: String?) = if (valor == PUBLICA.sap) PUBLICA else PRIVADA
    }
}

/** Metadados de uma visao (sem a config). `padrao` = e a visao que esta valendo como padrao para quem pergunta. */
data class VisaoInfo(
    val code: String,
    val nome: String,
    val visibilidade: Visibilidade,
    val dono: String,
    val donoNome: String?,
    val minha: Boolean,
    val podeEditar: Boolean,
    val padrao: Boolean,
    val versao: Int,
    val alterado: String?,
    val copiaDe: String?,
)

/** Resposta de GET /visoes/{code}, POST /visoes e PUT /visoes/{code}. */
data class VisaoCompleta(val catalogo: CatalogoResposta, val visao: VisaoInfo, val layout: LayoutVisao)

data class NovaVisao(val nome: String = "", val visibilidade: Visibilidade = Visibilidade.PRIVADA, val layout: LayoutVisao = LayoutVisao())

/** Todos os campos sao opcionais, menos `versao` (a que o front leu): diferente da gravada = 409. */
data class AlteraVisao(val versao: Int? = null, val nome: String? = null, val visibilidade: Visibilidade? = null, val layout: LayoutVisao? = null)

data class CopiaVisao(val nome: String = "")

/** `visao` nulo = padrao do sistema (o layout do catalogo). */
data class PadraoVisao(val visao: String? = null)

/** Visao padrao do usuario num relatorio (UDO REL_VISAO_PREF): U_Visao = Code da visao ou SISTEMA. */
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
class RelatorioVisaoPreferencia(
    var Code: String? = null,
    var Name: String? = null,
    var U_Relatorio: String? = null,
    var U_Dono: String? = null,
    var U_Visao: String? = null,
)
