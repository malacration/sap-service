package br.andrew.sap.model.sap.documents.base

import br.andrew.sap.infrastructure.json.asDoubleJackson2
import br.andrew.sap.infrastructure.json.asIntJackson2
import br.andrew.sap.infrastructure.json.asTextJackson2
import tools.jackson.core.JsonParser
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.JsonNode
import java.io.IOException

class DocumentLinesDeserializer : ValueDeserializer<DocumentLines>() {

    @Throws(IOException::class, JacksonException::class)
    override fun deserialize(jp: JsonParser, ctxt: DeserializationContext): DocumentLines {
        val node: JsonNode = ctxt.readTree(jp)
        val line = if(node.get("ItemCode") == null) {
            Service(
                node.get("UnitPrice")?.asTextJackson2() ?: "0",
                node.get("Quantity")?.asTextJackson2() ?: "0"
            ).also { it.setJson(node) }
        }
        else {
            Product(
                node.get("ItemCode").asTextJackson2(),
                node.get("Quantity")?.asTextJackson2() ?: "0",
                node.get("UnitPrice")?.asTextJackson2() ?: "0"
            ).also { it.setJson(node) }
        }
        line.LineTaxJurisdictions = parseTaxJurisdictions(node.get("LineTaxJurisdictions"))
        return line
    }

    private fun parseTaxJurisdictions(node: JsonNode?): List<LineTaxJurisdiction> {
        if (node == null || !node.isArray)
            return listOf()
        // values(): no Jackson 3 o JsonNode ganhou um map() proprio (transforma o no inteiro, nao os itens)
        return node.values().map { j ->
            LineTaxJurisdiction().also {
                it.JurisdictionType = j.get("JurisdictionType")?.takeIf { n -> !n.isNull }?.asIntJackson2()
                it.JurisdictionCode = j.get("JurisdictionCode")?.takeIf { n -> !n.isNull }?.asTextJackson2()
                it.TaxAmount = j.get("TaxAmount")?.takeIf { n -> !n.isNull }?.asDoubleJackson2()
                it.TaxRate = j.get("TaxRate")?.takeIf { n -> !n.isNull }?.asDoubleJackson2()
                it.Unencumbered = j.get("Unencumbered")?.takeIf { n -> !n.isNull }?.asTextJackson2()
            }
        }
    }
}
