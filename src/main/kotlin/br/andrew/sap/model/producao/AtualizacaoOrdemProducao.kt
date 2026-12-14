package br.andrew.sap.model.producao

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

class OrdemProducaoInvalidaException(mensagem: String) : RuntimeException(mensagem)

/**
 * Campos da ordem de producao que a tela de detalhe edita (PATCH /ordens-producao/{id}). Lista branca:
 * so estes dois UDFs vao para o Service Layer; qualquer outra chave no corpo e recusada (400), nunca
 * repassada. Chave ausente = nao mexe no campo; chave presente com null ou texto em branco = limpa o campo.
 *
 * `lote` e `validade` sao `null` quando a chave nao veio; `Valor(null)` quando veio para limpar.
 */
class AtualizacaoOrdemProducao private constructor(
    val lote: Valor<String>?,
    val validade: Valor<LocalDate>?,
) {

    data class Valor<T>(val valor: T?)

    /** Corpo do PATCH no Service Layer, so com as chaves que vieram. Null limpa o UDF no SAP. */
    fun paraSap(): Map<String, Any?> = buildMap {
        lote?.let { put(LOTE, it.valor) }
        validade?.let { put(VALIDADE, it.valor?.format(DateTimeFormatter.ISO_LOCAL_DATE)) }
    }

    companion object {
        const val LOTE = "U_lote_producao"
        const val VALIDADE = "U_validade_producao"
        // Mesmo tamanho do UDF criado em ProducaoFieldsConfiguration.
        const val LOTE_TAMANHO_MAXIMO = 20

        // uuuu + STRICT: recusa 2027-02-30 em vez de ajustar para 28/02.
        private val ISO_ESTRITO = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
        // Ano fora disso e digitacao pela metade no campo de data (ex.: 0202-03-27), nao uma validade.
        private const val ANO_MINIMO = 1900
        private const val ANO_MAXIMO = 2999

        fun de(corpo: Map<String, Any?>?): AtualizacaoOrdemProducao {
            if (corpo.isNullOrEmpty())
                throw OrdemProducaoInvalidaException("Informe $LOTE e/ou $VALIDADE.")
            val desconhecidas = corpo.keys - setOf(LOTE, VALIDADE)
            if (desconhecidas.isNotEmpty())
                throw OrdemProducaoInvalidaException("Campo não editável na ordem de produção: ${desconhecidas.sorted().joinToString()}.")
            return AtualizacaoOrdemProducao(
                lote = if (corpo.containsKey(LOTE)) Valor(lote(corpo[LOTE])) else null,
                validade = if (corpo.containsKey(VALIDADE)) Valor(validade(corpo[VALIDADE])) else null,
            )
        }

        private fun texto(campo: String, valor: Any?): String? {
            if (valor == null) return null
            if (valor !is String)
                throw OrdemProducaoInvalidaException("$campo deve ser texto.")
            return valor.trim().ifEmpty { null }
        }

        private fun lote(valor: Any?): String? {
            val lote = texto("Lote", valor) ?: return null
            if (lote.length > LOTE_TAMANHO_MAXIMO)
                throw OrdemProducaoInvalidaException("Lote com mais de $LOTE_TAMANHO_MAXIMO caracteres.")
            if (lote.any { it.isISOControl() })
                throw OrdemProducaoInvalidaException("Lote com caractere inválido.")
            return lote
        }

        private fun validade(valor: Any?): LocalDate? {
            val texto = texto("Validade", valor) ?: return null
            val data = try {
                LocalDate.parse(texto, ISO_ESTRITO)
            } catch (e: DateTimeParseException) {
                throw OrdemProducaoInvalidaException("Validade inválida: use o formato AAAA-MM-DD.")
            }
            if (data.year !in ANO_MINIMO..ANO_MAXIMO)
                throw OrdemProducaoInvalidaException("Validade inválida: ano ${data.year}.")
            return data
        }
    }
}

