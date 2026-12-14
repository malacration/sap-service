package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.sap.partner.BPBranchAssignment
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

class BPBranchAssignmentJsonTests  {
    @Test
    fun test(){
        val mapper = JacksonMappers.kotlin()
        val bplid = BPBranchAssignment().also { it.bplid = "2" }
        Assertions.assertEquals("{\"BPLID\":\"2\"}",mapper.writeValueAsString(bplid))
    }
}
