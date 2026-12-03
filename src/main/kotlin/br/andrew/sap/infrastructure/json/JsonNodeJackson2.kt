package br.andrew.sap.infrastructure.json

import tools.jackson.databind.JsonNode

/*
 * Leitura de JsonNode com a semantica do Jackson 2.
 *
 * No Jackson 3 os asText()/asInt()/asLong()/asDouble() passaram a lancar excecao quando o valor nao
 * converte (objeto, array, texto que nao e numero...) e o asText() de um null JSON virou "" em vez de
 * "null". O codigo que le as respostas do SAP/Keycloak/UzziPay foi escrito contando com o
 * comportamento antigo (ex.: DocumentLines compara com "null"), entao estas funcoes o reproduzem.
 */

/** `asText()` do Jackson 2: null JSON vira "null", objeto/array/ausente vira "". */
fun JsonNode.asTextJackson2(): String = when {
    isNull -> "null"
    isContainer || isMissingNode -> ""
    else -> asString("")
}

/** `asInt()` do Jackson 2: numero truncado, texto convertido (0 se nao for numero), boolean 1/0, resto 0. */
fun JsonNode.asIntJackson2(): Int = when {
    isNumber -> numberValue().toInt()
    isString -> stringValue().trim().let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() ?: 0 }
    isBoolean -> if (booleanValue()) 1 else 0
    else -> 0
}

/** `asLong()` do Jackson 2, com as mesmas regras de [asIntJackson2]. */
fun JsonNode.asLongJackson2(): Long = when {
    isNumber -> numberValue().toLong()
    isString -> stringValue().trim().let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() ?: 0L }
    isBoolean -> if (booleanValue()) 1L else 0L
    else -> 0L
}

/** `asDouble()` do Jackson 2: numero, texto convertido (0.0 se nao for numero), boolean 1/0, resto 0.0. */
fun JsonNode.asDoubleJackson2(): Double = when {
    isNumber -> numberValue().toDouble()
    isString -> stringValue().trim().toDoubleOrNull() ?: 0.0
    isBoolean -> if (booleanValue()) 1.0 else 0.0
    else -> 0.0
}

/** `textValue()` do Jackson 2: o texto se o no for string, null em qualquer outro caso. */
fun JsonNode.textValueJackson2(): String? = if (isString) stringValue() else null
