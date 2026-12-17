package br.andrew.sap.model.sap.documents.base

import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer

/**
 * TaxExtension.Incoterms vem do RDR12.Incoterms, que e NVARCHAR e tem lixo antigo ("9d", "9,", "O",
 * "00"...). Converter direto para Int derrubaria a leitura do documento inteiro por causa de um campo
 * so. Aqui: numero inteiro do JSON passa como esta; texto vale so se for um unico digito depois do
 * trim; qualquer outra coisa vira null, que o TipoFrete trata como INDEFINIDO.
 *
 * Null nao volta para o SAP (TaxExtension e NON_EMPTY): um PATCH do documento nao apaga o valor sujo.
 */
class IncotermsDeserializer : ValueDeserializer<Int?>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Int? = when (p.currentToken()) {
        JsonToken.VALUE_NUMBER_INT -> p.intValue
        JsonToken.VALUE_STRING -> p.string.trim().takeIf { it.length == 1 && it[0] in '0'..'9' }?.toInt()
        else -> {
            p.skipChildren()
            null
        }
    }
}
