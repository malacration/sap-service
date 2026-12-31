package br.andrew.sap.model.sap.documents

import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.DocumentLines
import br.andrew.sap.services.journal.EntryOriginalJournal
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.core.JsonParser
import tools.jackson.databind.DatabindException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal
import java.util.*
import br.andrew.sap.model.enums.Cancelled.tNO as tNO
import br.andrew.sap.model.enums.Cancelled.tYES as tYES


@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class Invoice(CardCode: String,
              @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "YYY-MM-dd", timezone = "UTC")
              DocDueDate: String?,
              DocumentLines: List<DocumentLines> = listOf(),
              BPL_IDAssignedToInvoice: String)
    : Document(CardCode, DocDueDate, DocumentLines, BPL_IDAssignedToInvoice), EntryOriginalJournal {

    //TODO não achei onde fica esse propriedade
    var header : String? = null

    /**
     * Operacao do portal que gravou o documento (UDF de DevolucaoEntregaConfiguration, em OINV e ORIN):
     * a devolucao de entrega (ORIN) e a reapropriacao do saldo da nota (OINV). A nova tentativa da mesma
     * operacao acha o documento por aqui, e o schedule estorno() deixa a devolucao do portal em paz.
     */
    var U_operacao_portal: String? = null
    var U_vf_contexto: String? = null

    @get:JsonIgnore
    @set:JsonProperty("DocumentReferences")
    @set:JsonDeserialize(using = ReferenciasDocumentoDeserializer::class)
    var documentReferences: List<ReferenciaDocumento?>? = null

    override fun toString(): String {
        return "OrderSales(CardCode='$CardCode', Branch='${getBPL_IDAssignedToInvoice()}', docEntry=$docEntry, docNum=$docNum, pedido_forca=$u_id_pedido_forca)"
    }

    @JsonIgnore
    override fun getMemoForJournal() : String{
        return getDefaultForJournal(this,"Nota fiscal de Saída")
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
class ReferenciaDocumento(
    @JsonProperty("RefDocEntr") val docEntry: Int?,
    @JsonProperty("RefObjType") val tipo: String?,
)

private class ReferenciasDocumentoDeserializer : ValueDeserializer<List<ReferenciaDocumento?>>() {
    override fun deserialize(parser: JsonParser, context: DeserializationContext): List<ReferenciaDocumento?>? {
        // Preserva a nota para que o fluxo de vínculo recuse uma coleção ilegível.
        val referencias = context.readTree(parser)
        if (!referencias.isArray) return null
        return try {
            context.readTreeAsValue(referencias, Array<ReferenciaDocumento?>::class.java).asList()
        } catch (_: DatabindException) {
            null
        }
    }
}
