package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.forca.Cliente
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.sap.partner.BusinessPartnerType
import br.andrew.sap.model.sap.partner.CpfCnpj
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

class BusinessPartnerJsonTest {

    @Test
    fun test(){
        val mapper = JacksonMappers.kotlin()
        val saida = mapper.writeValueAsString(
            BusinessPartner("cliente exemplo", BusinessPartnerType.C)
                .also { it.setCpfCnpj(CpfCnpj("12345678909")) })
        Assertions.assertTrue(saida.contains("BPFiscalTaxIDCollection"))
        Assertions.assertTrue(!saida.contains("BpfiscalTaxIDCollection"))
        println(saida)
    }


    @Test
    fun teste2(){
        val mapper = JacksonMappers.kotlin()
        val bp = Cliente("cliente exemplo","11144477735").getUpdateBusinessPartner("CLI0666")
        val saida = mapper.writeValueAsString(bp)
        println(saida)
    }
}
