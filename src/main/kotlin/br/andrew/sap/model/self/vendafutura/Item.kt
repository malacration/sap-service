package br.andrew.sap.model.self.vendafutura

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class Item(
    val U_itemCode : String,
    val U_description : String,
    val U_precoNegociado : Double,
    var U_quantity : Double,
    val U_precoBase : Double,
    val U_desconto : Double,
    val U_comissao : Double,
    val U_MeasureUnit : String
){
    fun close() {
        LineStatus = "C"
    }

    fun total(): BigDecimal {
        return BigDecimal(U_precoNegociado.toString()).multiply(BigDecimal(U_quantity))
    }

    /** Tabela de preco da linha: fixa qual comissao (e qual teto de desconto) valia para ela. */
    @JsonProperty("U_idTabela")
    @get:JsonInclude(value = JsonInclude.Include.CUSTOM, valueFilter = OmiteIdTabelaLinha::class) //so vai ao SAP depois de confirmado (CamposNovosVendaFutura)
    var U_idTabela : Int? = null

    @JsonProperty("LineId")
    var LineId : Int? = null
    val VisOrder get() = LineId
    var LineStatus : String? = null


    companion object{
        fun getAllProperties() : List<String>{
            return listOf(
                "DocEntry",
                "U_itemCode",
                "U_description",
                "U_precoNegociado",
                "U_quantity",
                "U_precoBase",
                "U_desconto",
                "U_comissao",
                "U_MeasureUnit",
                "U_idTabela",
                "LineId",
            )
        }
    }

}