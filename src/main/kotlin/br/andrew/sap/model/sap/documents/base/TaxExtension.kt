package br.andrew.sap.model.sap.documents.base

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonNaming

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class TaxExtension(
    var VehicleState: String? = null,
    @param:JsonDeserialize(using = IncotermsDeserializer::class)
    var Incoterms: Int? = null,
    var Vehicle: String? = null,
    var Carrier: String? = null
)
