package br.andrew.sap.services.comercial.sanitizacao

import br.andrew.sap.services.odbc.OdbcClient
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.boot.restclient.RestTemplateBuilder
import java.io.FileInputStream
import java.util.Properties

/** Somente leitura. Requer sap-odbc local e configuração ignorada pelo Git. */
class SanitizacaoContratoHomologacaoIT {
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_SAP_HMG_READ_ONLY", matches = "1")
    fun `previa completa da empresa HOMOLOG pode ser gerada sem escrita`() {
        val props = Properties().apply {
            FileInputStream("src/main/resources/application.properties").use { load(it) }
        }
        val schema = props.getProperty("sap.service.layer.companyDB")
        require(schema == "HOMOLOG") { "Este teste aceita somente o schema HOMOLOG." }
        val odbc = OdbcClient(RestTemplateBuilder(), props.getProperty("odbc.base-url"),
            props.getProperty("odbc.api-key"), 30)
        val consulta = SanitizacaoContratoConsulta(odbc,
            props.getProperty("venda-futura.sequencia_adiantamento").toInt(),
            props.getProperty("venda-futura.conta-controle"), false, schema)
        val itens = consulta.buscar()
        assertTrue(itens.isNotEmpty())
        assertTrue(itens.all { it.tipo in setOf("VFEC", "VFET") && it.transId > 0 && it.nota.docEntry > 0 })
        println("HOMOLOG: ${itens.size} candidatos, " +
            "VFEC=${itens.count { it.tipo == "VFEC" }}, VFET=${itens.count { it.tipo == "VFET" }}, " +
            "aptos=${itens.count { it.podeAplicar }}, bloqueados=${itens.count { !it.podeAplicar }}")
        val motivos = itens.flatMap { it.impedimentos }
            .map { it.replace(Regex("\\d{4}-\\d{2}-\\d{2}"), "<data>") }
            .groupingBy { it }.eachCount()
        println("HOMOLOG impedimentos agregados: $motivos")
    }
}
